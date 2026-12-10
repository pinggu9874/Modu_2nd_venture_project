"""Non-AI field operations. Server facts and manual decisions, never inferred safety."""
import base64, hashlib, json, math, uuid
from datetime import timedelta
from django.conf import settings
from django.db import transaction
from django.db.models import Sum
from django.shortcuts import get_object_or_404
from django.utils import timezone
from django.utils.dateparse import parse_datetime
from rest_framework.exceptions import PermissionDenied, ValidationError, AuthenticationFailed
from observations.models import Event, Source, DeviceCredential, MediaChunk, Observation
from observations.device_auth import eligible
from gatherings.models import EventState, Membership
from gatherings.services import role_for, Conflict, iso
from operations.models import ParticipantSourceLink, SafetyCase
from .models import FieldState, CaptureSession, ChannelBinding, FieldPacket, FieldAction

MODES = ('preparation','moving','free','gathering','instruction','rest')
def canonical(x): return json.dumps(x,sort_keys=True,separators=(',',':'),ensure_ascii=False,allow_nan=False)
def digest(x): return hashlib.sha256(canonical(x).encode()).hexdigest()
def bad(code='invalid_field_command'): raise ValidationError({'code':code})
def keys(d,required,optional=()):
    if not isinstance(d,dict) or not set(required)<=set(d) or set(d)-set(required)-set(optional): bad()
def uid(x):
    try:
        if not isinstance(x,str) or str(uuid.UUID(x))!=x: bad()
        return x
    except (ValueError,TypeError): bad()
def integer(x,low,high):
    if type(x)!=int or not low<=x<=high: bad()
    return x
def number(x,low,high):
    if type(x) not in (int,float) or not math.isfinite(x) or not low<=x<=high: bad()
    return x
def text(x,n):
    if not isinstance(x,str) or not x.strip() or len(x)>n or any(ord(c)<32 and c not in '\n\t' for c in x): bad()
    return x
def instant(x):
    try: t=parse_datetime(x) if isinstance(x,str) else None
    except ValueError: t=None
    if t is None or timezone.is_naive(t): bad('invalid_time')
    return t
def teacher(event,user):
    if role_for(event,user)!='teacher': raise PermissionDenied()
def closed(event): return EventState.objects.filter(event=event,ended_at__isnull=False).exists()
def session_json(s):
    return {'id':str(s.pk),'teacher_id':s.teacher_id,'label':s.label,'started_at':iso(s.started_at),'ended_at':iso(s.ended_at),
        'channels':[{'source_id':str(b.pk),'modality':b.source.modality,'kind':b.source.kind,'enabled':b.source.enabled} for b in s.channels.select_related('source').all()]}

def validate_command(d):
    keys(d,('request_id','action','expected_revision','data'));uid(d['request_id']);integer(d['expected_revision'],0,2147483646)
    a=d['action'];v=d['data']
    if a=='start_session':
        keys(v,('session_id','label','sources'));uid(v['session_id']);text(v['label'],80)
        if not isinstance(v['sources'],list) or not 1<=len(v['sources'])<=3:bad()
        for x in v['sources']:uid(x)
        if len(set(v['sources']))!=len(v['sources']):bad()
    elif a=='end_session': keys(v,('session_id',));uid(v['session_id'])
    elif a=='set_mode':
        keys(v,('mode',))
        if v['mode'] not in MODES:bad()
    elif a=='publish_plan':
        keys(v,('title','place','instructions','due_at','zone'),('groups',))
        text(v['title'],100);text(v['place'],100);text(v['instructions'],1000)
        groups=v.get('groups',[])
        if not isinstance(groups,list) or len(groups)>30:bad('invalid_groups')
        seen=set();names=set()
        for group in groups:
            keys(group,('name','members'));name=text(group['name'],40)
            if name in names or not isinstance(group['members'],list) or not 1<=len(group['members'])<=100:bad('invalid_groups')
            names.add(name)
            for mid in group['members']:
                integer(mid,1,2**53-1)
                if mid in seen:bad('duplicate_group_member')
                seen.add(mid)
        if v['due_at'] is not None:instant(v['due_at'])
        if v['zone'] is not None:
            keys(v['zone'],('lat','lon','radius_m'));number(v['zone']['lat'],-90,90);number(v['zone']['lon'],-180,180);number(v['zone']['radius_m'],10,50000)
    elif a=='notice':
        keys(v,('text','priority','expires_at'));text(v['text'],500);integer(v['priority'],1,3);instant(v['expires_at'])
    elif a=='ack_notice':
        keys(v,('notice_id','stage'));text(v['notice_id'],100)
        if v['stage'] not in ('received','output_reported','human_ack'):bad()
    elif a=='annotation':
        keys(v,('topic','member_id','note','evidence_id','confirmed'))
        if v['topic'] not in ('clothing','speaker','risk_candidate','assistant_request','activity_correction'):bad()
        if v['member_id'] is not None:integer(v['member_id'],1,2**53-1)
        text(v['note'],1000)
        if v['evidence_id'] is not None:uid(v['evidence_id'])
        if type(v['confirmed'])!=bool:bad()
    elif a=='register_clothing':
        keys(v,('member_id','rgb48','description','face_excluded','previous_id'));integer(v['member_id'],1,2**53-1);text(v['description'],300)
        if v['face_excluded'] is not True:bad('clothing_only_required')
        if v['previous_id'] is not None:uid(v['previous_id'])
        try: pixels=base64.b64decode(v['rgb48'],validate=True)
        except (ValueError,TypeError):bad('invalid_image')
        if len(pixels)!=48*48*3:bad('invalid_image')
    elif a=='listen_request':
        keys(v,('member_id','reason','expires_at'));integer(v['member_id'],1,2**53-1);text(v['reason'],300);instant(v['expires_at'])
    elif a=='stop_listen': keys(v,('request_id',));uid(v['request_id'])
    elif a=='respond_listen':
        keys(v,('target','state'));uid(v['target'])
        if v['state'] not in ('accepted','declined','stopped'):bad()
    else:bad()
    return d

@transaction.atomic
def command(event_id,user,raw):
    d=validate_command(raw);event=get_object_or_404(Event.objects.select_for_update(),pk=event_id)
    if d['action']=='respond_listen':
        if role_for(event,user)!='student':raise PermissionDenied()
        m=get_object_or_404(Membership,event=event,user=user,active=True,role='student');target=d['data']['target']
        req=get_object_or_404(FieldAction,event=event,request_id=target,command__action='listen_request',command__data__member_id=m.pk)
    else:teacher(event,user)
    previous=FieldAction.objects.filter(actor=user,request_id=d['request_id']).first();h=digest(d)
    if previous:
        if previous.event_id!=event.pk or previous.digest!=h:raise Conflict('request_reused')
        return previous.result
    state,_=FieldState.objects.get_or_create(event=event);a=d['action'];v=d['data']
    # Acknowledgements remain independent of competing plan revisions and event closure.
    if a not in ('ack_notice','end_session','stop_listen','respond_listen'):
        if closed(event):raise Conflict('event_closed')
        if state.revision!=d['expected_revision']:raise Conflict('revision_changed')
    if a=='start_session':
        if event.owner_id!=user.pk:raise PermissionDenied('Only owner can bind source credentials.')
        sources=list(Source.objects.filter(event=event,pk__in=v['sources'],enabled=True))
        if len(sources)!=len(v['sources']) or len({x.modality for x in sources})!=len(sources):bad('invalid_sources')
        if ChannelBinding.objects.filter(source__in=sources).exists() or ParticipantSourceLink.objects.filter(source__in=sources).exists():raise Conflict('source_already_attributed')
        if CaptureSession.objects.filter(pk=v['session_id']).exists():raise Conflict('session_exists')
        if CaptureSession.objects.filter(event=event,teacher=user,ended_at=None).count()>=4:raise Conflict('session_limit')
        s=CaptureSession.objects.create(id=v['session_id'],event=event,teacher=user,label=v['label'])
        for source in sources:ChannelBinding.objects.create(source=source,session=s)
    elif a=='end_session':
        s=get_object_or_404(CaptureSession,event=event,id=v['session_id'])
        if s.teacher_id!=user.pk and event.owner_id!=user.pk:raise PermissionDenied()
        if s.ended_at is None:s.ended_at=timezone.now();s.save(update_fields=['ended_at'])
    elif a=='set_mode':state.mode=v['mode']
    elif a=='publish_plan':
        ids={mid for g in v.get('groups',[]) for mid in g['members']}
        if ids and Membership.objects.filter(event=event,role='student',active=True,user__is_active=True,pk__in=ids).count()!=len(ids):bad('inactive_or_foreign_group_member')
        state.plan={**v,'version':state.revision+1,'published_by':user.pk,'published_at':iso(timezone.now())}
    elif a in ('notice','listen_request'):
        expiry=instant(v['expires_at']);now=timezone.now()
        if not now<expiry<=now+timedelta(hours=1):bad('invalid_expiry')
        if a=='listen_request':get_object_or_404(Membership,event=event,pk=v['member_id'],role='student',active=True,user__is_active=True)
    elif a=='ack_notice':
        if v['notice_id'] not in {x['id'] for x in notices(event,user)}:raise Conflict('notice_no_longer_active')
    elif a=='annotation':
        if v['member_id'] is not None:get_object_or_404(Membership,event=event,pk=v['member_id'],role='student',active=True)
        if v['evidence_id'] is not None:get_object_or_404(FieldPacket,pk=v['evidence_id'],binding__session__event=event)
    elif a=='register_clothing':
        get_object_or_404(Membership,event=event,pk=v['member_id'],role='student',active=True,user__is_active=True)
        old=FieldAction.objects.filter(event=event,command__action='register_clothing',command__data__member_id=v['member_id']).order_by('-id').first()
        if (str(old.request_id) if old else None)!=v['previous_id']:raise Conflict('clothing_version_changed')
        if FieldAction.objects.filter(event=event,command__action='register_clothing').count()>=500:raise Conflict('clothing_limit_preserve_existing')
    elif a=='stop_listen':get_object_or_404(FieldAction,event=event,request_id=v['request_id'],command__action='listen_request')
    elif a=='respond_listen':
        if closed(event) or instant(req.command['data']['expires_at'])<=timezone.now() or FieldAction.objects.filter(event=event,command__action='stop_listen',command__data__request_id=target).exists():raise Conflict('request_expired_or_stopped')
        prev=FieldAction.objects.filter(event=event,actor=user,command__action=a,command__data__target=target).order_by('-id').first()
        if (prev and (prev.command['data']['state']!='accepted' or v['state']!='stopped')) or (not prev and v['state']=='stopped'):raise Conflict('invalid_listen_transition')
    if a not in ('ack_notice','respond_listen'):state.revision+=1;state.save()
    result={'event_id':str(event.pk),'actor_id':user.pk,'request_id':d['request_id'],'command_digest':h,'revision':state.revision,'committed_at':iso(timezone.now()),'state':'committed'}
    FieldAction.objects.create(event=event,actor=user,request_id=d['request_id'],digest=h,command=d,result=result)
    return result

def distance(a,b):
    lat1,lat2=map(math.radians,(a['lat'],b['lat']));dl=math.radians(b['lon']-a['lon']);dt=lat2-lat1
    return 6371000*2*math.asin(min(1,math.sqrt(math.sin(dt/2)**2+math.cos(lat1)*math.cos(lat2)*math.sin(dl/2)**2)))

def locations(event):
    out=[];now=timezone.now()
    from django.db.models import OuterRef, Subquery
    from .models import OfflineRecord
    recent = FieldPacket.objects.filter(binding_id=OuterRef('pk'), kind='location', clock_skew=False)
    offline = OfflineRecord.objects.filter(event=event, source_id=OuterRef('pk'),
        session_id=OuterRef('session_id'), channel='location', disposition='verified_offline')
    bindings = list(ChannelBinding.objects.filter(session__event=event, source__modality='location')
        .select_related('session', 'source')
        .annotate(latest_packet=Subquery(recent.order_by('-observed_at', '-id').values('pk')[:1]),
                  latest_offline=Subquery(offline.order_by('-measured', '-id').values('pk')[:1]))[:100])
    packets = FieldPacket.objects.in_bulk([b.latest_packet for b in bindings if b.latest_packet])
    recovered = OfflineRecord.objects.in_bulk([b.latest_offline for b in bindings if b.latest_offline])
    event_open = bool(bindings) and not closed(event)
    for b in bindings:
        p = packets.get(b.latest_packet)
        late = recovered.get(b.latest_offline)
        use_late=late is not None and (p is None or late.measured>p.observed_at)
        measured=late.measured if use_late else p.observed_at if p else None
        position=late.payload['payload'] if use_late else p.payload if p else None
        identifier=late.pk if use_late else p.pk if p else None
        age=max(0,(now-measured).total_seconds()) if measured else None
        out.append({'source_id':str(b.pk),'teacher_id':b.session.teacher_id,'session_id':str(b.session_id),'label':b.session.label,
            'packet_id':str(identifier) if identifier else None,'position':position,'observed_at':iso(measured) if measured else None,
            'age_seconds':age,'stale':age is None or age>30,'collecting':b.session.ended_at is None and event_open and b.source.enabled})
    return out

def student_locations(event):
    out=[];now=timezone.now()
    for link in ParticipantSourceLink.objects.filter(source__event=event,source__modality='location',source__enabled=True,ended_at=None,member__active=True,member__user__is_active=True).select_related('source','member').order_by('id')[:100]:
        obs=Observation.objects.filter(source=link.source).order_by('-received_at','-id').first()
        valid=obs and obs.status=='observed' and not obs.clock_skew and obs.observed_at and obs.payload
        pos={'lat':obs.payload['latitude'],'lon':obs.payload['longitude'],'accuracy_m':obs.payload['accuracy_m']} if valid else None
        age=max(0,(now-obs.observed_at).total_seconds()) if valid else None
        out.append({'source_id':str(link.source_id),'member_id':link.member_id,'label':link.member.display_name,'position':pos,'observed_at':iso(obs.observed_at) if valid else None,'age_seconds':age,'stale':age is None or age>30,'collecting':not closed(event)})
    from fieldwork.sharing import latest_locations
    for row in latest_locations(event):
        previous = next((value for value in out if value['member_id'] == row['member_id']), None)
        if previous and previous['observed_at'] and instant(previous['observed_at']) >= instant(row['observed_at']):
            continue
        if previous:
            out.remove(previous)
        out.append({'source_id': 'share-'+str(row['member_id']), 'member_id': row['member_id'],
                    'label': row['name'], 'position': {key: row[key] for key in ('lat','lon','accuracy_m')},
                    'observed_at': row['observed_at'], 'age_seconds': row['age_seconds'],
                    'stale': row['stale'], 'collecting': row['collecting'], 'packet_id': row['packet_id']})
    return out

def notices(event,user):
    now=timezone.now();out=[]
    for c in SafetyCase.objects.filter(event=event).exclude(state='resolved').select_related('member').order_by('-sequence')[:100]:
        out.append({'id':'case:'+str(c.pk)+':'+str(c.revision),'priority':3 if c.origin=='student_sos' else 2,'text':('SOS 접수' if c.origin=='student_sos' else '학생 호출 확인')+' · '+c.member.display_name,'created_at':iso(c.received_at),'expires_at':None,'kind':'safety_case','case_id':str(c.pk)})
        # Explicit synthetic roster format, never speak arbitrary student display names.
        import re
        if c.origin=='student_sos' and re.fullmatch(r'[1-9]조 합성[가나다라]', c.member.display_name):
            out[-1]['demo_speech']='학생 SOS, '+c.member.display_name
        if c.origin=='teacher_call' and not c.student_response_at and now-c.received_at>timedelta(seconds=60):out.append({'id':'timeout:'+str(c.pk),'priority':2,'text':c.member.display_name+' · 호출 후 60초 미응답','kind':'response_timeout','created_at':iso(c.received_at),'expires_at':None})
    for a in FieldAction.objects.filter(event=event,command__action='notice').order_by('-id')[:100]:
        v=a.command['data']
        if instant(v['expires_at'])>now and not closed(event):out.append({'id':'notice:'+str(a.request_id),**v,'created_at':iso(a.created_at),'kind':'manual'})
    if not closed(event):
        state=FieldState.objects.filter(event=event).first()
        for loc in locations(event)+student_locations(event):
            if not loc['collecting']:continue
            code='location_stale' if loc['stale'] else None
            zone=state.plan.get('zone') if state else None
            if not code and zone and loc['position']['accuracy_m']<=100 and distance(loc['position'],zone)-loc['position']['accuracy_m']>zone['radius_m']:code='outside_candidate'
            if code:out.append({'id':'rule:'+loc['source_id']+':'+code,'priority':1,'text':loc['label']+' · '+('위치 갱신 확인 필요' if code=='location_stale' else '경계 밖 위치 후보 · 직접 확인 필요'),'kind':code,'created_at':loc['observed_at'],'expires_at':None})
        if state and state.plan.get('due_at') and instant(state.plan['due_at'])<=now:out.append({'id':'schedule:'+str(state.plan['version']),'priority':1,'text':'예정 시각 도래 · '+state.plan['title'],'kind':'schedule','created_at':state.plan['due_at'],'expires_at':None})
        for b in ChannelBinding.objects.filter(session__event=event,session__ended_at=None).select_related('session')[:100]:
            p=FieldPacket.objects.filter(binding=b,kind='status',observed_at__gte=now-timedelta(seconds=60),clock_skew=False).order_by('-observed_at').first()
            if p and p.payload['battery_percent']<=15:out.append({'id':'battery:'+str(b.pk),'priority':1,'text':b.session.label+' · 배터리 부족','kind':'battery','created_at':iso(p.observed_at),'expires_at':None})
    return sorted(out,key=lambda x:(-x['priority'],x['id']))

def validate_packet(d,modality):
    keys(d,('request_id','session_id','boot_id','sequence','monotonic_ms','observed_at','kind','payload'))
    for k in ('request_id','session_id','boot_id'):uid(d[k])
    integer(d['sequence'],0,2**53-1);integer(d['monotonic_ms'],0,2**53-1);instant(d['observed_at']);p=d['payload'];kind=d['kind']
    if kind=='location' and modality=='location':
        keys(p,('lat','lon','accuracy_m'));number(p['lat'],-90,90);number(p['lon'],-180,180);number(p['accuracy_m'],0,100000)
    elif kind=='audio' and modality=='audio':
        keys(p,('codec','sample_rate','channels','pcm','presentation_time_us','origin'))
        if p['codec']!='pcm_s16le' or p['sample_rate'] not in (8000,16000,24000,48000) or p['channels'] not in (1,2) or p['origin'] not in ('phone_microphone','glasses_dat','synthetic'):bad()
        integer(p['presentation_time_us'],0,2**53-1)
        try: raw=base64.b64decode(p['pcm'],validate=True)
        except (ValueError,TypeError):bad('invalid_pcm')
        if not 2<=len(raw)<=12000 or len(raw)%(2*p['channels']):bad('invalid_pcm')
    elif kind=='clock_anchor' and modality=='location':
        keys(p,('video_source_id','stream_id','first_pts_us','phone_elapsed_ms','anchor_error_ms','basis'))
        uid(p['video_source_id']);uid(p['stream_id'])
        integer(p['first_pts_us'],0,2**53-1);integer(p['phone_elapsed_ms'],0,2**53-1)
        integer(p['anchor_error_ms'],0,10000)
        if p['basis']!='phone_callback_receipt':bad('invalid_clock_basis')
    elif kind=='status':
        keys(p,('battery_percent','permission','connection'),('storage_bytes','free_bytes','network','capture','location_permission','microphone_permission','notification_permission','phone_temperature_deci_c','glasses_battery_percent','video_received'));integer(p['battery_percent'],0,100)
        if 'phone_temperature_deci_c' in p:integer(p['phone_temperature_deci_c'],-400,1250)
        if 'glasses_battery_percent' in p:integer(p['glasses_battery_percent'],1,100)
        if 'video_received' in p:
            v=p['video_received']
            keys(v,('width','height','fps_x100','bitrate_bps','window_ms'))
            for k,lo,hi in [('width',1,8192),('height',1,8192),('fps_x100',0,24000),('bitrate_bps',0,200000000),('window_ms',1000,5000)]:integer(v[k],lo,hi)
        if p['permission'] not in ('granted','denied','unknown') or p['connection'] not in ('connected','disconnected','unknown'):bad()
        for key in ('storage_bytes','free_bytes'):
            if key in p:integer(p[key],0,2**53-1)
        if 'network' in p and p['network'] not in ('wifi','cellular','ethernet','other','offline'):bad()
        if 'capture' in p and p['capture'] not in ('allowed','offline_allowed','blocked'):bad()
        for key in ('location_permission','microphone_permission','notification_permission'):
            if key in p and p[key] not in ('granted','denied','unknown'):bad()
    else:bad('modality_mismatch')
    return d

def read_event_lock(event_id):
    from django.db import connection
    from django.http import Http404
    if connection.vendor=='postgresql':
        with connection.cursor() as c:
            c.execute('SELECT id FROM observations_event WHERE id=%s FOR SHARE',[event_id])
            if not c.fetchone():raise Http404()
    else:get_object_or_404(Event.objects.select_for_update(),pk=event_id)

def device_binding(principal,event_id,source_id,*,mutates_event=False):
    if principal.source_id!=source_id:raise PermissionDenied()
    if mutates_event:
        # command() also locks the event for writing. Acquire that mode before the
        # source lock, so another feed reader cannot deadlock a shared-lock upgrade.
        get_object_or_404(Event.objects.select_for_update(),pk=event_id)
    else:
        read_event_lock(event_id)
    get_object_or_404(Source.objects.select_for_update(),pk=source_id,event_id=event_id)
    cred=get_object_or_404(DeviceCredential.objects.select_for_update(of=('self',)).select_related('source__event__owner'),pk=principal.credential_id,source_id=source_id,source__event_id=event_id)
    if not eligible(cred,timezone.now()):raise AuthenticationFailed()
    b=get_object_or_404(ChannelBinding.objects.select_related('session__teacher','session__event','source'),source=cred.source)
    if cred.created_at<b.session.started_at:raise PermissionDenied('Issue a new credential after teacher binding.')
    teacher(b.session.event,b.session.teacher)
    return b,cred

MAX_AUDIO_BATCH = 16


def ingest(principal, event_id, source_id, raw):
    return ingest_packets(principal, event_id, source_id, [raw])[0]


@transaction.atomic
def ingest_packets(principal, event_id, source_id, packets, *, audio_batch=False):
    binding, credential = device_binding(principal, event_id, source_id)
    return ingest_bound(binding,credential,packets,audio_batch)


def ingest_bound(binding,credential,packets,audio_batch):
    from django.db.models import Q
    from . import storage,blobs

    if not 1 <= len(packets) <= MAX_AUDIO_BATCH:
        bad('invalid_batch_count')
    if audio_batch and (binding.source.modality != 'audio' or binding.source.kind != 'meta_glasses'):
        raise PermissionDenied('Glasses audio binding required.')
    rows = []
    ids = set()
    slots = set()
    for raw in packets:
        d = validate_packet(raw, binding.source.modality)
        if d['session_id'] != str(binding.session_id):
            raise PermissionDenied('Session scope mismatch.')
        if audio_batch and d['kind'] != 'audio':
            bad('audio_batch_kind')
        if d['kind'] == 'clock_anchor':
            if not ChannelBinding.objects.filter(source_id=d['payload']['video_source_id'],
                    session=binding.session, source__modality='video').exists():
                raise PermissionDenied('Video clock/session mismatch.')
        if d['kind'] == 'audio':
            required = {'glasses_dat':'meta_glasses', 'phone_microphone':'smartphone', 'synthetic':'development'}
            if required[d['payload']['origin']] != binding.source.kind:
                raise PermissionDenied('Audio origin/source mismatch.')
        slot = (d['boot_id'], d['sequence'])
        if d['request_id'] in ids or slot in slots:
            raise Conflict('duplicate_batch_identity')
        ids.add(d['request_id'])
        slots.add(slot)
        encoded = canonical(d).encode()
        rows.append((d, hashlib.sha256(encoded).hexdigest(), len(encoded)))

    existing = {str(p.request_id): p for p in FieldPacket.objects.filter(binding=binding, request_id__in=ids)}
    new = []
    slot_filter = Q()
    for d, digest_value, size in rows:
        previous = existing.get(d['request_id'])
        if previous:
            if previous.digest != digest_value:
                raise Conflict('request_reused')
            if ('pcm_object_sha256' in previous.payload or 'pcm_pack_sha256' in previous.payload) and blobs.field_payload(previous.payload)!=d['payload']:
                raise Conflict('stored_body_mismatch')
            previous.binding = binding
            continue
        observed = instant(d['observed_at'])
        new.append(FieldPacket(binding=binding, credential=credential, request_id=d['request_id'],
            sequence=d['sequence'], boot_id=d['boot_id'], monotonic_ms=d['monotonic_ms'],
            observed_at=observed, kind=d['kind'], payload=d['payload'], digest=digest_value, size=size,
            clock_skew=observed > timezone.now()+timedelta(seconds=5)))
        slot_filter |= Q(boot_id=d['boot_id'], sequence=d['sequence'])

    if new:
        if binding.session.ended_at or closed(binding.session.event):
            raise Conflict('capture_closed_preserve_local')
        from .profiles import permitted
        if not permitted(binding.session.event,binding.session_id):
            raise Conflict('device_storage_preflight_required')
        if FieldPacket.objects.filter(slot_filter, binding=binding).exists():
            raise Conflict('sequence_reused')
        if not storage.reserve(binding.session.event_id,binding.source_id,sum(p.size for p in new),len(new),'field'):
            raise Conflict('storage_full_preserve_local')
        if blobs.root():
            # One durable private object per received group; every row still carries
            # its own digest, size, exact receipt, and bounded verified slice.
            chunks=[(p,base64.b64decode(p.payload['pcm'],validate=True)) for p in new if p.kind=='audio']
            if chunks:
                packed=blobs.store_blob(b''.join(data for _,data in chunks))
                offset=0
                for packet,data in chunks:
                    payload=dict(packet.payload);payload.pop('pcm')
                    payload.update(pcm_pack_sha256=packed,pcm_offset=offset,pcm_length=len(data),
                                   pcm_part_sha256=hashlib.sha256(data).hexdigest())
                    packet.payload=payload
                    offset+=len(data)
        FieldPacket.objects.bulk_create(new)
        existing.update((str(p.request_id),p) for p in new)
    return [receipt(existing[d['request_id']]) for d, _, _ in rows]


def receipt(p):return {'request_id':str(p.request_id),'source_id':str(p.binding_id),'session_id':str(p.binding.session_id),'digest':p.digest,'packet_id':str(p.pk),'received_at':iso(p.received_at)}
