from django.http import HttpResponse
from django.shortcuts import get_object_or_404
from django.middleware.csrf import get_token
from django.utils.html import format_html,format_html_join
from django.db import transaction
from observations.models import Event
from .models import FieldPacket,OfflineRecord
from . import services as s
from .retention import approve
from .offline import is_teacher

def review(request,event_id):
    event=get_object_or_404(Event,pk=event_id)
    if not is_teacher(event,request.user):return HttpResponse(status=403)
    answer=''
    if request.method=='POST':
        from rest_framework.exceptions import APIException
        import uuid
        try:
            with transaction.atomic():
                event=Event.objects.select_for_update().get(pk=event_id);s.teacher(event,request.user)
                row=get_object_or_404(FieldPacket.objects.select_related('binding'),pk=s.uid(request.POST.get('packet_id')),binding__session__event=event)
                rq=dict(operation_id=str(uuid.uuid4()),request_id=str(row.request_id),session_id=str(row.binding.session_id),packet_id=str(row.pk),digest=row.digest,reason=request.POST.get('reason'))
                result=approve(event,row.binding_id,request.user,rq)
                answer='폰에 입력할 요청 ID, 승인 ID — '+result['request_id']+', '+result['approval']
        except APIException as exc:return HttpResponse(status=exc.status_code)
    elif request.method!='GET':return HttpResponse(status=405)
    quarantined=OfflineRecord.objects.filter(event=event,disposition='quarantined')
    latest=quarantined.order_by('-received').values_list('channel','measured','reason')[:20]
    lines=format_html_join('', '<li>{} · {} · {}</li>',latest)
    candidates=FieldPacket.objects.filter(binding__session__event=event).order_by('-received_at').values_list('id','kind','observed_at')[:20]
    options=format_html_join('','<option value="{}">{} · {}</option>',candidates)
    return HttpResponse(format_html('<meta charset="utf-8"><h1>행사 기록 확인</h1><p>격리 {}건</p><ul>{}</ul><h2>폰 원본 한 건 정리 승인</h2><p>서버 원본과 기기 영수증은 유지됩니다. 최근 20건에서 선택하거나 서버 행 ID를 입력하세요.</p><form method="post"><input type="hidden" name="csrfmiddlewaretoken" value="{}"><input required name="packet_id" list="c"><datalist id="c">{}</datalist><input required maxlength="300" name="reason" placeholder="승인 사유"><button>30분 유효 승인 발급</button></form><p>{}</p>',quarantined.count(),lines,get_token(request),options,answer))
