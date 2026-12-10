"""A scoped recovery ticket can deposit captured data, never read it or grant live access."""
import base64,hashlib,hmac,json,uuid,re
from datetime import timedelta,datetime,timezone as tz
from django.core import signing
from django.db import transaction
from django.http import JsonResponse,HttpResponse
from django.middleware.csrf import get_token
from django.shortcuts import get_object_or_404
from django.utils import timezone
from django.utils.html import format_html,format_html_join
from rest_framework.response import Response
from rest_framework.permissions import AllowAny
from rest_framework.exceptions import PermissionDenied
from observations.json_input import decode_json,InvalidJSONInput
from observations.models import DeviceCredential,Event
from observations.device_auth import eligible
from observations.views import InputView
from gatherings.models import EventState
from .models import FieldAction,ChannelBinding,FieldState,OfflineRecord,OfflineCutoff
from . import services as s,storage,blobs

CHANNELS=('location','status','audio','video')
SALT='field-offline-capture-v068'
def policy(event):
    row=FieldAction.objects.filter(event=event,command__action='offline_policy').order_by('-id').first()
    return row.command['minutes'] if row else dict.fromkeys(CHANNELS,0)

def is_teacher(event,user):
    if not user.is_authenticated:return False
    from rest_framework.exceptions import NotFound
    try:return s.role_for(event,user)=='teacher'
    except NotFound:return False

def settings_view(request,event_id):
    event=get_object_or_404(Event,pk=event_id)
    if not is_teacher(event,request.user):return HttpResponse(status=403)
    if request.method=='POST':
        try:minutes={k:int(request.POST[k]) for k in CHANNELS}
        except (KeyError,ValueError):return HttpResponse(status=400)
        if any(m not in range(11) for m in minutes.values()):return HttpResponse(status=400)
        with transaction.atomic():
            event=Event.objects.select_for_update().get(pk=event_id);s.teacher(event,request.user)
            if s.closed(event):return HttpResponse(status=409)
            cmd={'action':'offline_policy','minutes':minutes}
            FieldAction.objects.create(event=event,actor=request.user,request_id=uuid.uuid4(),digest=s.digest(cmd),command=cmd,result=minutes)
    elif request.method!='GET':return HttpResponse(status=405)
    labels=['교사 위치','단말 상태','안경 음성','안경 영상'];values=policy(event)
    inputs=format_html_join('', '<p><label>{} <input name="{}" type="number" min="0" max="10" required value="{}"> 분</label></p>',[(name,k,values[k]) for name,k in zip(labels,CHANNELS)])
    return HttpResponse(format_html('<meta charset="utf-8"><h1>행사별 오프라인 수집</h1><p>0분은 중지입니다. 허용 시간은 마지막 서버 확인부터 최대 10분입니다.</p><form method="post"><input type="hidden" name="csrfmiddlewaretoken" value="{}">{}<button>행사 설정 저장</button></form>',get_token(request),inputs))

def grant(binding,loc_cred):
    now=timezone.now();mins=policy(binding.session.event)
    if not any(mins.values()) or s.closed(binding.session.event) or binding.session.ended_at:return None
    from .profiles import permitted
    if not permitted(binding.session.event,binding.session_id):return None
    sources={}
    for ch in binding.session.channels.select_related('source__event__owner'):
        cred=loc_cred if ch.pk==binding.pk else DeviceCredential.objects.filter(source_id=ch.pk,revoked_at=None,expires_at__gt=now).order_by('-created_at').first()
        if not cred or not eligible(cred,now) or cred.created_at<binding.session.started_at:continue
        keys=('location','status') if ch.source.modality=='location' else (ch.source.modality,)
        for k in keys:
            if k in CHANNELS and mins[k]:sources[k]={'src':str(ch.pk),'cred':str(cred.pk),'ms':min(mins[k]*60000,int((cred.expires_at-now).total_seconds()*1000))}
    if not sources:return None
    record={'event':str(binding.session.event_id),'session':str(binding.session_id),'loc':str(binding.pk),'phone':str(loc_cred.pk),
            'issued':int(now.timestamp()*1000),'channels':sources}
    return {**record,'ticket':signing.dumps(record,salt=SALT,compress=True)}

def validate_payload(channel,p):
    if channel in ('location','status','audio'):
        s.validate_packet(p,'location' if channel!='audio' else 'audio')
        if p['kind']!=channel or channel=='audio' and p['payload']['origin']!='glasses_dat':s.bad()
    else:
        s.keys(p,('stream','pts','width','height','config','hevc'),('frame','part','parts','frame_sha256'))
        if any(k in p for k in ('frame','part','parts','frame_sha256')):
            if not all(k in p for k in ('frame','part','parts','frame_sha256')):s.bad()
            s.uid(p['frame']);s.integer(p['parts'],1,8);s.integer(p['part'],0,p['parts']-1)
            if not isinstance(p['frame_sha256'],str) or not re.fullmatch('[0-9a-f]{64}',p['frame_sha256']):s.bad()
        s.uid(p['stream']);s.integer(p['pts'],0,2**53-1);s.integer(p['width'],1,8192);s.integer(p['height'],1,8192)
        if type(p['config']) is not bool:s.bad()
        try:raw=base64.b64decode(p['hevc'],validate=True)
        except (TypeError,ValueError):s.bad()
        if not 1<=len(raw)<=262144:s.bad()

class OfflineDeposit(InputView):
    authentication_classes=[]
    permission_classes=[AllowAny]
    @transaction.atomic
    def post(self,request,event_id,source_id):
        token=request.headers.get('Authorization','')
        try:
            proof=signing.loads(request.headers.get('X-Offline-Ticket',''),salt=SALT,max_age=86400)
            if (proof['event'],proof['loc'])!=(str(event_id),str(source_id)) or not token.startswith('Device '):raise ValueError()
            phone=DeviceCredential.objects.get(pk=proof['phone'],source_id=source_id,source__event_id=event_id)
            if not hmac.compare_digest(hashlib.sha256(token[7:].encode()).hexdigest(),phone.secret_digest):raise ValueError()
        except (signing.BadSignature,ValueError,KeyError,DeviceCredential.DoesNotExist):raise PermissionDenied()
        raw=request.stream.read(512*1024+1) if request.stream is not None else b''
        wire=hashlib.sha256(raw).hexdigest()
        if request.headers.get('X-Content-SHA256')!=wire:s.bad('wire_mismatch')
        try:d=decode_json(raw,max_bytes=512*1024)
        except (InvalidJSONInput,AttributeError):s.bad('invalid_offline_record')
        s.keys(d,('id','channel','offset_ms','uncertainty_ms','payload'))
        rid=s.uid(d['id']);ch=d['channel']
        if not isinstance(ch,str) or ch not in proof['channels']:raise PermissionDenied()
        spec=proof['channels'][ch];delta=s.integer(d['offset_ms'],0,86400000);unc=s.integer(d['uncertainty_ms'],0,60000)
        validate_payload(ch,d['payload'])
        if ch!='video' and (d['payload']['session_id']!=proof['session'] or d['payload']['request_id']!=rid):s.bad('offline_identity_mismatch')
        digest=s.digest({'grant':proof,'body':d})
        def receipt(row):return {'id':str(row.pk),'source_id':str(row.source_id),'session_id':str(row.session_id),'disposition':row.disposition,'reason':row.reason,'wire_sha256':wire,'received_at':s.iso(row.received)}
        s.read_event_lock(event_id)
        event=get_object_or_404(Event,pk=event_id)
        binding=get_object_or_404(ChannelBinding.objects.select_related('session__teacher','source'),source_id=spec['src'],session_id=proof['session'],session__event=event)
        # Live intake, credential rotation, and FK checks all touch Source. Acquire
        # the involved sources first, in one order, before either credential.
        from observations.models import Source
        list(Source.objects.select_for_update(no_key=True).filter(
            event_id=event_id, pk__in=[source_id,binding.pk]).order_by('pk').values_list('pk',flat=True))
        credentials = {str(c.pk):c for c in DeviceCredential.objects.select_for_update().filter(
            pk__in=[proof['phone'],spec['cred']]).order_by('pk')}
        phone=credentials.get(proof['phone'])
        original=credentials.get(spec['cred'])
        if not phone or not original or original.source_id != binding.pk or phone.source_id != source_id:
            raise PermissionDenied()
        old=OfflineRecord.objects.filter(pk=rid).first()
        if old:
            if old.digest!=digest:raise s.Conflict('offline_id_reused')
            return Response(receipt(old))
        # Existing exact receipts remain readable during the old one-day window.
        # Creating additional records requires a ticket issued in the last 30 minutes.
        try:
            signing.loads(request.headers['X-Offline-Ticket'],salt=SALT,max_age=1800)
        except signing.SignatureExpired:raise PermissionDenied('deposit_window_expired_preserve_local')
        when=datetime.fromtimestamp((proof['issued']+delta)/1000,tz.utc);upper=when+timedelta(milliseconds=unc)
        state=EventState.objects.filter(event=event).first()
        stops=[state.ended_at if state else None,binding.session.ended_at,original.revoked_at,original.expires_at,phone.revoked_at,phone.expires_at]
        scopes=['source:'+str(binding.pk),'source:'+str(source_id),'user:'+str(event.owner_id),
                'user:'+str(binding.session.teacher_id),'event:'+str(event_id),
                'member:'+str(event_id)+':'+str(binding.session.teacher_id)]
        cutoffs=OfflineCutoff.objects.filter(scope__in=scopes,at__gte=datetime.fromtimestamp(proof['issued']/1000,tz.utc))
        reason=''
        if delta+unc>=spec['ms']:reason='lease_expired_or_uncertain'
        elif any(t and upper>=t for t in stops):reason='closure_or_revocation_boundary'
        elif cutoffs.filter(at__lte=upper).exists():reason='permission_revoked_since_grant'
        elif cutoffs.exists():reason='permission_changed_before_upload'
        elif original.revoked_at or phone.revoked_at or binding.session.ended_at or state and state.ended_at:reason='closed_before_upload_review'
        elif upper>timezone.now()+timedelta(seconds=2):reason='clock_uncertain'
        elif not binding.source.enabled or not event.owner.is_active or not binding.session.teacher.is_active or (event.owner_id!=binding.session.teacher_id and not s.Membership.objects.filter(event=event,user=binding.session.teacher,active=True,role='teacher').exists()):reason='authority_uncertain'
        elif FieldAction.objects.filter(event=event,command__action='offline_policy',created_at__gt=datetime.fromtimestamp(proof['issued']/1000,tz.utc),created_at__lte=upper).exists():reason='policy_changed'
        if ch!='video' and abs((s.instant(d['payload']['observed_at'])-when).total_seconds())>2+unc/1000:reason='measurement_clock_uncertain'
        size=len(s.canonical(d['payload']).encode())
        if reason:
            from django.conf import settings
            from django.db import connection
            from django.db.models import Count, Sum
            if connection.vendor == 'postgresql':
                with connection.cursor() as c:
                    c.execute('SELECT pg_advisory_xact_lock(hashtextextended(%s,71))',
                              ['offline-quarantine:'+str(event_id)])
            totals = OfflineRecord.objects.filter(event=event,disposition='quarantined').aggregate(
                n=Count('pk'),used=Sum('size'))
            if totals['n'] >= getattr(settings,'OFFLINE_QUARANTINE_EVENT_PACKETS',512) or (
                    (totals['used'] or 0)+size > getattr(settings,'OFFLINE_QUARANTINE_EVENT_BYTES',4194304)):
                raise s.Conflict('quarantine_full_preserve_local')
        if not storage.reserve(event_id,binding.pk,size,1,'media' if ch=='video' else 'field'):raise s.Conflict('storage_full_preserve_local')
        payload=d['payload']
        if blobs.root() and ch in ('video','audio'):
            payload=dict(payload)
            if ch=='video':payload['hevc_object_sha256']=blobs.store_blob(base64.b64decode(payload.pop('hevc')))
            else:
                p=dict(payload['payload']);p['pcm_object_sha256']=blobs.store_blob(base64.b64decode(p.pop('pcm')));payload['payload']=p
        row=OfflineRecord.objects.create(id=rid,event=event,source=binding.source,session_id=proof['session'],channel=ch,measured=when,size=size,
                    digest=digest,disposition='quarantined' if reason else 'verified_offline',reason=reason,payload=payload)
        return Response(receipt(row),status=201)
