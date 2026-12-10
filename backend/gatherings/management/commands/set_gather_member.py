"""Trusted server operator provisioning, not public self-enrollment or teacher verification."""
import hashlib,json,uuid
from django.contrib.auth import get_user_model
from django.core.management.base import BaseCommand,CommandError
from django.db import transaction
from django.db.models import F
from django.utils import timezone
from observations.models import Event
from gatherings.models import EventState,Membership,Receipt


class Command(BaseCommand):
    help='Provision an EXISTING account into an event; server operator access required. Frozen targets never change.'
    def add_arguments(self,p):
        for name in ('event','owner','username','display-name','reason','request-id'):p.add_argument('--'+name,required=True)
        p.add_argument('--role',choices=['student','teacher'],required=True)
        p.add_argument('--disable',action='store_true')
    @transaction.atomic
    def handle(self,*args,**o):
        try:event_id=uuid.UUID(o['event']);key=uuid.UUID(o['request_id'])
        except ValueError:raise CommandError('Valid event and request UUIDs required')
        if not o['reason'].strip() or len(o['reason'])>300 or not o['display_name'].strip() or len(o['display_name'])>80:raise CommandError('Display name and reason required, within 80 / 300 characters')
        if not Event.objects.filter(pk=event_id).update(name=F('name')):raise CommandError('Event not found')
        e=Event.objects.select_related('owner').get(pk=event_id)
        if e.owner.username!=o['owner'] or not e.owner.is_active:raise CommandError('Active event owner must be named')
        u=get_user_model().objects.filter(username=o['username'],is_active=True).first()
        if not u or u.pk==e.owner_id:raise CommandError('Existing active non-owner account required')
        data={'action':'roster_provision','user_id':u.pk,'display_name':o['display_name'],'role':o['role'],'active':not o['disable'],'reason':o['reason']}
        digest=hashlib.sha256(json.dumps(data,sort_keys=True).encode()).hexdigest()
        old=Receipt.objects.filter(event=e,actor=e.owner,request_id=key).first()
        if old:
            if old.digest!=digest:raise CommandError('Request ID reused with different content')
            self.stdout.write(json.dumps({**old.result,'replayed':True}));return
        m=Membership.objects.filter(event=e,user=u).first()
        before={'role':m.role,'active':m.active,'display_name':m.display_name,'disposition':m.disposition,'attendance_review_required':m.attendance_review_required} if m else None
        attendance={'disposition':'expected','attendance_review_required':True} if data['active'] and data['role']=='student' and (not m or not m.active or m.role!='student') else {}
        m,_=Membership.objects.update_or_create(event=e,user=u,defaults={**{k:data[k] for k in ['role','active','display_name']},'join_invitation_id':None,**attendance})
        state,_=EventState.objects.get_or_create(event=e);state.revision+=1;state.save()
        result={'request_id':str(key),'action':'roster_provision','revision':state.revision,'committed_at':timezone.now().isoformat(),'replayed':False,'execution_context':'trusted_server_operator','membership':{'id':m.pk,'disposition':m.disposition,'attendance_review_required':m.attendance_review_required}}
        Receipt.objects.create(event=e,actor=e.owner,request_id=key,digest=digest,command={**data,'before':before},result=result)
        self.stdout.write(json.dumps(result))
