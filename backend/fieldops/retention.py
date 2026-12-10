"""Teacher-authorized cleanup of a confirmed device copy, never server deletion."""
from datetime import timedelta
from django.db import transaction
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.exceptions import PermissionDenied
from rest_framework.response import Response
from observations.views import InputView
from observations.device_auth import IsDevicePrincipal, DeviceAuthentication
from observations.models import Event
from . import services as s
from .blobs import field_payload
from .models import FieldPacket,FieldAction

def match(event, source_id, data):
    if not s.closed(event):raise s.Conflict('event_still_active')
    p=get_object_or_404(FieldPacket.objects.select_related('binding__session'),pk=s.uid(data['packet_id']),
        binding_id=source_id,binding__session__event=event,request_id=s.uid(data['request_id']))
    if str(p.binding.session_id)!=data['session_id'] or p.digest!=data['digest']:raise s.Conflict('receipt_mismatch')
    return p

class TeacherCleanup(InputView):
    @transaction.atomic
    def post(self,request,event_id,source_id):
        event=get_object_or_404(Event.objects.select_for_update(),pk=event_id)
        s.teacher(event,request.user)
        if request.headers.get('X-Workflow-Actor')!=str(request.user.pk):raise PermissionDenied()
        return Response(approve(event,source_id,request.user,request.data))

def approve(event,source_id,actor,d):
    s.keys(d,('operation_id','packet_id','request_id','session_id','digest','reason'))
    op=s.uid(d['operation_id']);s.text(d['reason'],300);p=match(event,source_id,d)
    cmd={'action':'approve_device_cleanup','source_id':str(source_id),**d};digest=s.digest(cmd)
    old=FieldAction.objects.filter(actor=actor,request_id=op).first()
    if old:
        if old.event_id!=event.pk or old.digest!=digest:raise s.Conflict('request_reused')
        return old.result
    decision={'approval':op,'actor':actor.pk,'expires_at':s.iso(timezone.now()+timedelta(minutes=30)),**s.receipt(p)}
    FieldAction.objects.create(event=event,actor=actor,request_id=op,digest=digest,command=cmd,result=decision)
    return decision

class VerifyCleanup(InputView):
    authentication_classes=[DeviceAuthentication]
    permission_classes=[IsDevicePrincipal]
    @transaction.atomic
    def post(self,request,event_id,source_id):
        binding,_=s.device_binding(request.user,event_id,source_id)
        d=request.data;s.keys(d,('approval','packet_id','request_id','session_id','digest','body'))
        grant=get_object_or_404(FieldAction.objects.select_related('actor'),event_id=event_id,request_id=s.uid(d['approval']),
            command__action='approve_device_cleanup',command__source_id=str(source_id),command__packet_id=d['packet_id'],command__request_id=d['request_id'])
        s.teacher(binding.session.event,grant.actor)
        if not grant.actor.is_active or s.instant(grant.result['expires_at'])<=timezone.now():raise PermissionDenied()
        p=match(binding.session.event,source_id,d)
        body=s.validate_packet(d['body'],binding.source.modality)
        if (s.digest(body)!=p.digest or field_payload(p.payload)!=body['payload'] or p.kind!=body['kind'] or
            str(p.boot_id)!=body['boot_id'] or p.sequence!=body['sequence'] or p.monotonic_ms!=body['monotonic_ms'] or
            p.observed_at!=s.instant(body['observed_at'])):raise s.Conflict('stored_body_mismatch')
        return Response(grant.result)
