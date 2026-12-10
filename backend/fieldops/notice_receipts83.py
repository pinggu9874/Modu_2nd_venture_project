"""Read back a device's notice command without executing it or confirming human receipt."""
from rest_framework.exceptions import PermissionDenied
from django.utils import timezone
from django.db.models import Q
from . import services as s
from .models import ChannelBinding,FieldAction

def lookup(binding, raw):
    s.keys(raw,('session_id','command'))
    session=binding.session
    if str(session.pk)!=str(s.uid(raw['session_id'])) or binding.source.modality!='location':
        raise PermissionDenied()
    cmd=s.validate_command(raw['command'])
    if cmd['action']!='ack_notice' or cmd['data']['stage'] not in ('received','output_reported'):
        raise PermissionDenied()
    digest=s.digest(cmd)
    existing=FieldAction.objects.filter(event_id=session.event_id,actor_id=session.teacher_id,request_id=cmd['request_id']).first()
    state='no_matching_receipt'
    receipt=None
    if existing:
        if existing.digest!=digest or existing.command!=cmd:raise s.Conflict('request_reused')
        # Legacy command receipts do not contain the originating source. Only recover when
        # the session history identifies exactly one possible bound teacher location channel.
        sources=list(ChannelBinding.objects.filter(session__event_id=session.event_id,session__teacher_id=session.teacher_id,
            session__started_at__lte=existing.created_at,source__modality='location')
            .filter(Q(session__ended_at__isnull=True)|Q(session__ended_at__gte=existing.created_at))
            .values_list('session_id','source_id')[:2])
        if sources==[(session.pk,binding.source_id)]:
            receipt=existing.result
            state='received'
        else:state='ambiguous_scope'
    return {'event_id':str(session.event_id),'session_id':str(session.pk),'source_id':str(binding.source_id),
            'request_id':cmd['request_id'],'command_digest':digest,'checked_at':s.iso(timezone.now()),
            'state':state,'receipt':receipt}
