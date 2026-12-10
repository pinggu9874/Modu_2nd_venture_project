"""Offline teacher checklist: bounded encrypted-client snapshot, append-only manual evidence.

No offline check changes a student's reply, a case, or gathering attendance automatically.
Every accepted/duplicate receipt is bound to exact command, actor, event and device session.
"""
import uuid
from datetime import timedelta
from django.core import signing
from django.db import transaction, IntegrityError
from django.db.models import Max
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.exceptions import PermissionDenied
from rest_framework.response import Response
from observations.models import Event
from observations.views import InputView
from observations.device_auth import DeviceAuthentication, IsDevicePrincipal
from gatherings.models import Membership, Round, Target
from .models import FieldAction, FieldState
from .views import WireParser, wire_payload
from . import services as s

SALT='teacher-offline80';MAX_AGE=12*3600

def scope(event,actor,binding=None):
    return {'event_id':str(event.pk),'actor_id':actor.pk,
            'session_id':str(binding.session_id) if binding else '',
            'source_id':str(binding.pk) if binding else ''}

def snapshot(event,actor,binding=None):
    s.teacher(event,actor)
    if s.closed(event) or binding and binding.session.ended_at:raise PermissionDenied('Event or session closed.')
    members=list(Membership.objects.filter(event=event,role='student',active=True,user__is_active=True).order_by('pk')[:301])
    if len(members)>300:s.bad('offline_roster_limit')
    latest={x['member_id']:x['at'] for x in Target.objects.filter(round__event=event,member__in=members).values('member_id').annotate(at=Max('acknowledged_at'))}
    plan=FieldState.objects.filter(event=event).values_list('plan',flat=True).first() or {}
    groups={mid:g['name'] for g in plan.get('groups',[]) for mid in g.get('members',[])}
    current=Round.objects.filter(event=event,status='open').order_by('-number').first()
    now=timezone.now();identity=scope(event,actor,binding)
    signed={**identity,'snapshot_id':str(uuid.uuid4()),'members':[m.pk for m in members],'issued_at':s.iso(now)}
    return {**identity,'snapshot_id':signed['snapshot_id'],'snapshot_token':signing.dumps(signed,salt=SALT,compress=True),
        'generated_at':s.iso(now),'expires_at':s.iso(now+timedelta(seconds=MAX_AGE)),
        'place':current.place if current else plan.get('place',''),
        'round_id':str(current.pk) if current else None,
        'members':[{'id':m.pk,'name':m.display_name,'group':groups.get(m.pk,''),'last_response_at':s.iso(latest.get(m.pk))} for m in members],
        'limitations':'오프라인 사본은 현재 안전·응답을 보장하지 않습니다. 서버 미연결 중 SOS 수신 불가 — 직접 확인',
        'manual_checks_are_audit_only':True}

def record(event,actor,body,binding=None):
    s.teacher(event,actor)
    s.keys(body,('request_id','snapshot_token','member_id','checked','client_observed_at','client_sequence'))
    rid=s.uid(body['request_id']);s.text(body['snapshot_token'],20000)
    if type(body['member_id']) is not int or type(body['checked']) is not bool or type(body['client_sequence']) is not int or not 0<=body['client_sequence']<2**53:s.bad('invalid_manual_check')
    observed=s.instant(body['client_observed_at'])
    # Serialize exact command identity per actor/event; late evidence is not a retroactive attendance mutation.
    digest=s.digest(body);old=FieldAction.objects.filter(actor=actor,request_id=rid).first()
    identity=scope(event,actor,binding)
    if old:
        if old.event_id!=event.pk or old.digest!=digest or old.command.get('action')!='offline_check80' or any(old.result.get(k)!=v for k,v in identity.items()):
            raise s.Conflict('request_reused')
        return old.result,409
    try:proof=signing.loads(body['snapshot_token'],salt=SALT,max_age=MAX_AGE)
    except signing.BadSignature:s.bad('offline_snapshot_expired_or_invalid')
    if any(proof.get(k)!=v for k,v in identity.items()):raise PermissionDenied('Snapshot scope mismatch.')
    if body['member_id'] not in proof.get('members',[]):raise PermissionDenied('Member not in cached roster.')
    member=get_object_or_404(Membership,event=event,pk=body['member_id'],role='student')
    now=timezone.now();reason=''
    if s.closed(event):reason='event_closed'
    elif binding and binding.session.ended_at:reason='session_closed'
    elif not member.active or not member.user.is_active:reason='membership_changed'
    elif observed>now+timedelta(seconds=5) or observed<s.instant(proof['issued_at'])-timedelta(seconds=5):reason='client_time_uncertain'
    result={**identity,'request_id':rid,'command_digest':digest,'member_id':member.pk,'checked':body['checked'],
        'client_observed_at':body['client_observed_at'],'received_at':s.iso(now),
        'disposition':'review_required' if reason else 'recorded','reason':reason,
        'attendance_mutated':False,'snapshot_id':proof['snapshot_id']}
    try:
        # Different event locks do not serialize the actor-wide request uniqueness key.
        # A savepoint keeps the outer transaction usable after a concurrent collision.
        with transaction.atomic():
            FieldAction.objects.create(event=event,actor=actor,request_id=rid,digest=digest,
                command={'action':'offline_check80','data':body},result=result)
    except IntegrityError as exc:
        if getattr(getattr(exc.__cause__,'diag',None),'constraint_name',None)!='field_actor_request':
            raise
        old=FieldAction.objects.filter(actor=actor,request_id=rid).first()
        if old and old.event_id==event.pk and old.digest==digest and old.command.get('action')=='offline_check80' and all(old.result.get(k)==v for k,v in identity.items()):
            return old.result,409
        raise s.Conflict('request_reused')
    return result,201

class TeacherOffline80(InputView):
    parser_classes=[WireParser]
    @transaction.atomic
    def get(self,request,event_id):
        s.read_event_lock(event_id);event=get_object_or_404(Event,pk=event_id)
        return Response(snapshot(event,request.user))
    @transaction.atomic
    def post(self,request,event_id):
        if request.headers.get('X-Workflow-Actor')!=str(request.user.pk):raise PermissionDenied()
        event=get_object_or_404(Event.objects.select_for_update(),pk=event_id)
        body,wire=wire_payload(request);result,status=record(event,request.user,body)
        return Response({**result,'wire_sha256':wire,'duplicate':status==409},status=status)

class DeviceTeacherOffline80(InputView):
    authentication_classes=[DeviceAuthentication];permission_classes=[IsDevicePrincipal];parser_classes=[WireParser]
    @transaction.atomic
    def get(self,request,event_id,source_id):
        b,_=s.device_binding(request.user,event_id,source_id)
        if b.source.modality!='location':raise PermissionDenied()
        return Response(snapshot(b.session.event,b.session.teacher,b))
    @transaction.atomic
    def post(self,request,event_id,source_id):
        b,_=s.device_binding(request.user,event_id,source_id,mutates_event=True)
        if b.source.modality!='location':raise PermissionDenied()
        body,wire=wire_payload(request);result,status=record(b.session.event,b.session.teacher,body,b)
        return Response({**result,'wire_sha256':wire,'duplicate':status==409},status=status)
