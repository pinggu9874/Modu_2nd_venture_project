"""Advisory storage plans. Never changes admission limits or reserves disk space."""
import json, math
from pathlib import Path
from django.db import transaction
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.exceptions import PermissionDenied
from rest_framework.response import Response
from observations.models import Event, Source
from observations.views import InputView
from . import services as s, storage, profiles
from .models import FieldAction

RATES=json.loads(Path(__file__).with_name('planning_rates78.json').read_text())
MIB=1<<20

def estimate(hours, teachers):
    seconds=hours*3600*1.25
    field=math.ceil(RATES['field_bps']*seconds)*teachers
    video=math.ceil(RATES['video_bps']*seconds)
    packets=math.ceil(RATES['video_pps']*seconds)
    phone=math.ceil(RATES['phone_bps']*seconds)
    return dict(field_bytes=field, source_bytes=video, event_bytes=field+video*teachers,
                video_packets_per_source=packets, video_packets_total=packets*teachers,
                phone_bytes_per_device=phone)

def assess(event, hours, teachers):
    projected=estimate(hours,teachers); limits=storage.limits()
    glob=storage.usage('global'); evt=storage.usage('event:'+str(event.pk))
    sources=[storage.usage('source:'+str(pk)) for pk in Source.objects.filter(event=event,modality='video').values_list('pk',flat=True)]
    source_bytes=max((x.media_bytes for x in sources),default=0)
    source_packets=max((x.media_packets for x in sources),default=0)
    required={
        'FIELD_STORAGE_LIMIT_BYTES':glob.field_bytes+projected['field_bytes'],
        'MEDIA_SOURCE_LIMIT_BYTES':source_bytes+projected['source_bytes'],
        'EVENT_STORAGE_LIMIT_BYTES':evt.total+projected['event_bytes'],
        'TOTAL_STORAGE_LIMIT_BYTES':glob.total+projected['event_bytes'],
        'MEDIA_SOURCE_PACKETS':source_packets+projected['video_packets_per_source'],
        'MEDIA_TOTAL_PACKETS':glob.media_packets+projected['video_packets_total']}
    warnings=[{'code':key,'required':value,'configured':limits[key]} for key,value in required.items() if value>limits[key]]
    phone=profiles.selected(event)
    if projected['phone_bytes_per_device']>phone['mib']*MIB:
        warnings.append(dict(code='PHONE_PROFILE',required=projected['phone_bytes_per_device'],configured=phone['mib']*MIB))
    try:
        if not storage.free_ok(limits,projected['event_bytes']): warnings.append(dict(code='SERVER_DISK_HEADROOM'))
    except OSError: warnings.append(dict(code='SERVER_DISK_UNAVAILABLE'))
    recommendation={key:(math.ceil(value/(64*MIB))*64*MIB if key.endswith('BYTES') else math.ceil(value/10000)*10000) for key,value in required.items()}
    recommended_phone=next((v for v in profiles.SIZES if v*MIB>=projected['phone_bytes_per_device']),None)
    return dict(event_id=str(event.pk),checked_at=s.iso(timezone.now()),hours=hours,teachers=teachers,
        projected=projected,limits=limits,required_including_existing=required,recommended_limits= recommendation,
        selected_phone_mib=phone['mib'],recommended_phone_mib=recommended_phone,
        phone_start_free_required_bytes=(phone['mib']+1024)*MIB,warnings=warnings,
        advisory_only=True,limits_changed=False,preparation_open=profiles.preparation_open(event),
        limitations=['기존 실측에 25% 여유를 더한 추정이며 수집 시간을 보장하지 않습니다.',
        '학생 공유, 다른 행사 증가량, DB·백업·암호화 부가 용량은 별도 확인해야 합니다.',
        '폰의 기존 보존 자료와 실제 여유 공간은 앱 시작 검사에서 확인합니다.',
        '전체 field 한도는 모든 행사가 공유합니다. 한도 증액은 별도 운영 결정입니다.'])

class StoragePlan(InputView):
    def get(self,request,event_id):
        event=get_object_or_404(Event,pk=event_id);s.teacher(event,request.user)
        row=FieldAction.objects.filter(event=event,command__action='storage_plan78').order_by('-id').first()
        d=row.command if row else dict(hours=1,teachers=1)
        result=assess(event,d['hours'],d['teachers'])
        result['selection']={'by':row.actor_id,'at':s.iso(row.created_at)} if row else None
        return Response(result)

    @transaction.atomic
    def post(self,request,event_id):
        event=get_object_or_404(Event.objects.select_for_update(),pk=event_id);s.teacher(event,request.user)
        if request.headers.get('X-Workflow-Actor')!=str(request.user.pk):raise PermissionDenied()
        d=request.data;s.keys(d,('request_id','hours','teachers'))
        rid=s.uid(d['request_id']);hours=s.integer(d['hours'],1,4);teachers=s.integer(d['teachers'],1,10)
        if hours not in (1,4):s.bad('invalid_duration')
        cmd=dict(action='storage_plan78',hours=hours,teachers=teachers);digest=s.digest(cmd)
        old=FieldAction.objects.filter(actor=request.user,request_id=rid).first()
        if old:
            if old.event_id!=event.pk or old.digest!=digest:raise s.Conflict('request_reused')
            return Response(old.result)
        if not profiles.preparation_open(event):raise s.Conflict('preparation_closed')
        result=assess(event,hours,teachers)
        FieldAction.objects.create(event=event,actor=request.user,request_id=rid,digest=digest,command=cmd,result=result)
        return Response(result)
