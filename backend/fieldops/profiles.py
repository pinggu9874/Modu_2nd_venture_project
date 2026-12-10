import uuid
from django.db import transaction
from django.http import HttpResponse
from django.middleware.csrf import get_token
from django.shortcuts import get_object_or_404
from django.utils.html import format_html,format_html_join
from rest_framework.response import Response
from rest_framework.exceptions import PermissionDenied
from observations.models import Event,MediaChunk
from observations.device_auth import IsDevicePrincipal, DeviceAuthentication
from observations.views import InputView
from . import services as s
from .models import FieldAction,FieldState,FieldPacket,OfflineRecord

SIZES=(256,512,1536,3072)
MIB=1<<20
def selected(event):
    row=FieldAction.objects.filter(event=event,command__action='phone_storage_profile').order_by('-id').first()
    return {'mib':row.command['mib'],'selected_by':row.actor_id,'selected_at':s.iso(row.created_at)} if row else {'mib':256,'selected_by':None,'selected_at':None}

def preparation_open(event):
    from fieldwork.models import StudentShare,StudentSample
    from django.utils import timezone
    state=FieldState.objects.filter(event=event).first()
    return (not s.closed(event) and (not state or state.mode=='preparation')
        and not FieldAction.objects.filter(event=event,command__action='device_storage_start').exists()
        and not FieldPacket.objects.filter(binding__session__event=event).exists()
        and not MediaChunk.objects.filter(source__event=event).exists()
        and not StudentSample.objects.filter(share__event=event).exists()
        and not StudentShare.objects.filter(event=event,stopped_at=None,expires_at__gt=timezone.now()).exists()
        and not OfflineRecord.objects.filter(event=event).exists())

def permitted(event,session_id):
    size=selected(event)['mib']
    return size==256 or session_id is not None and FieldAction.objects.filter(event=event,
        command__action='device_storage_start',command__session_id=str(session_id),command__mib=size).exists()

def choose(request,event_id):
    from .offline import is_teacher
    event=get_object_or_404(Event,pk=event_id)
    if not is_teacher(event,request.user):return HttpResponse(status=403)
    if request.method=='POST':
        try:mib=int(request.POST['mib'])
        except (ValueError,KeyError):return HttpResponse(status=400)
        if mib not in SIZES:return HttpResponse(status=400)
        with transaction.atomic():
            event=Event.objects.select_for_update().get(pk=event_id);s.teacher(event,request.user)
            if not preparation_open(event):return HttpResponse('수집 시작 후 또는 준비 단계 밖에서는 변경할 수 없습니다.',status=409)
            cmd={'action':'phone_storage_profile','mib':mib}
            FieldAction.objects.create(event=event,actor=request.user,request_id=uuid.uuid4(),digest=s.digest(cmd),command=cmd,result={'mib':mib})
    elif request.method!='GET':return HttpResponse(status=405)
    cur=selected(event);labels=('256MiB','512MiB','1.5GiB','3GiB')
    options=format_html_join('', '<label><input type="radio" required name="mib" value="{}">{} (시작 여유 {}MiB)</label><br>',[(n,label,n+1024) for n,label in zip(SIZES,labels)])
    from .planning78 import assess
    plan=FieldAction.objects.filter(event=event,command__action='storage_plan78').order_by('-id').first()
    selected_plan=plan.command if plan else dict(hours=1,teachers=1)
    forecast=assess(event,selected_plan['hours'],selected_plan['teachers'])
    warning_rows=format_html_join('', '<li>{}: 필요 {} / 설정 {}</li>',[(w['code'],w.get('required','확인 필요'),w.get('configured','확인 필요')) for w in forecast['warnings']])
    warning=format_html('<section><h2>시작 전 폰·서버 한도 확인</h2><p>{}시간 · 교사 {}명 기준. 추정이며 수집 시간을 보장하지 않습니다. 폰 프로필을 골라도 서버 한도는 바뀌지 않습니다. 아래 수치는 바이트 또는 조각 수입니다.</p><p>{}</p><ul>{}</ul><p>폰 시작 시 필요한 여유 공간: {}MiB. 미확인 원본은 자동 삭제하지 않습니다.</p></section>',selected_plan['hours'],selected_plan['teachers'],'한도 불일치 경고' if forecast['warnings'] else '설정 한도 내 추정 · 실제 폰 여유는 시작 전에 다시 검사',warning_rows,cur['mib']+1024)
    response=HttpResponse(format_html('<meta charset="utf-8"><meta name="viewport" content="width=device-width"><h1>행사 준비 · 단말 저장 프로필</h1><p>현재 {}MiB · 선택한 교사 {} · 서버 기록 시각 {}</p>{}<form method="post"><input type="hidden" name="csrfmiddlewaretoken" value="{}">{}<button>선택 기록</button></form>',cur['mib'],cur['selected_by'] or '기본값',cur['selected_at'] or '초기 설정',warning,get_token(request),options))
    response['Cache-Control']='private, no-store'
    return response

class StartStorage(InputView):
    authentication_classes=[DeviceAuthentication]
    permission_classes=[IsDevicePrincipal]
    @transaction.atomic
    def post(self,request,event_id,source_id):
        event=get_object_or_404(Event.objects.select_for_update(),pk=event_id)
        binding,_=s.device_binding(request.user,event_id,source_id)
        if binding.source.modality!='location':raise PermissionDenied()
        d=request.data;s.keys(d,('request_id','session_id','mib','free_bytes'))
        rid=s.uid(d['request_id']);mib=s.integer(d['mib'],256,3072);free=s.integer(d['free_bytes'],0,2**53-1)
        if d['session_id']!=str(binding.session_id) or s.closed(event) or binding.session.ended_at:raise s.Conflict('capture_closed')
        if mib!=selected(event)['mib']:raise s.Conflict('profile_changed')
        if free<(mib+1024)*MIB:raise s.Conflict('insufficient_profile_headroom')
        cmd={'action':'device_storage_start','session_id':str(binding.session_id),'source_id':str(source_id),'mib':mib}
        digest=s.digest(cmd);old=FieldAction.objects.filter(actor=binding.session.teacher,request_id=rid).first()
        if old:
            if old.event_id!=event.pk or old.digest!=digest:raise s.Conflict('request_reused')
            return Response(old.result)
        result={**cmd,'event_id':str(event.pk),'request_id':rid,'free_bytes_at_start':free}
        FieldAction.objects.create(event=event,actor=binding.session.teacher,request_id=rid,digest=digest,command=cmd,result=result)
        return Response(result)
