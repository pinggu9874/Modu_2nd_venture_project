"""Staff-only, idempotent event creation with explicitly selected phone storage profiles."""
import hashlib
import re
import uuid
from django.contrib.auth import get_user_model
from django.db import transaction
from django.shortcuts import get_object_or_404
from rest_framework import serializers
from rest_framework.exceptions import PermissionDenied
from rest_framework.response import Response
from .models import Event
from .serializers import StrictSerializer
from .views import InputView, event_json
from fieldops.models import FieldAction
from fieldops import services as s, profiles
from fieldops.planning78 import assess

PROFILES={'default':None,'1h-1t':(1,1,1536),'1h-3t':(1,3,1536),'4h-1t':(4,1,3072),'4h-3t':(4,3,3072)}

class Creation(StrictSerializer):
    request_id=serializers.UUIDField()
    name=serializers.CharField(max_length=100,allow_blank=False)
    profile=serializers.ChoiceField(choices=tuple(PROFILES))

def actor(request):
    if not get_user_model().objects.filter(pk=request.user.pk,is_active=True,is_staff=True).exists():
        raise PermissionDenied('Prototype event provisioning requires a staff account.')
    if request.headers.get('X-Workflow-Actor')!=str(request.user.pk):raise PermissionDenied()

class EventCreate79(InputView):
    def get(self,request):
        if not request.query_params:
            return Response({'can_create':get_user_model().objects.filter(pk=request.user.pk,is_active=True,is_staff=True).exists()})
        actor(request)
        s.keys(request.query_params,('request_id','wire_sha256'))
        rid=s.uid(request.query_params['request_id']);digest=request.query_params['wire_sha256']
        if not re.fullmatch('[a-f0-9]{64}',digest):s.bad('invalid_digest')
        row=FieldAction.objects.filter(actor=request.user,request_id=rid).first()
        if row:
            if row.command.get('action')!='event_create79' or row.digest!=digest:raise s.Conflict('request_reused')
            return Response(row.result)
        return Response(dict(state='not_recorded',actor_id=request.user.pk,request_id=str(rid),wire_sha256=digest))

    @transaction.atomic
    def post(self,request):
        actor(request)
        raw=request.body
        form=Creation(data=request.data);form.is_valid(raise_exception=True);d=form.validated_data
        digest=hashlib.sha256(raw).hexdigest();rid=d['request_id']
        # Serialize only creation for this staff actor; no event or ingest hot-path lock changes.
        get_object_or_404(get_user_model().objects.select_for_update(),pk=request.user.pk,is_active=True,is_staff=True)
        old=FieldAction.objects.filter(actor=request.user,request_id=rid).first()
        if old:
            if old.command.get('action')!='event_create79' or old.digest!=digest:raise s.Conflict('request_reused')
            return Response(old.result)
        event=Event.objects.create(owner=request.user,name=d['name'])
        selected=PROFILES[d['profile']]
        if selected:
            hours,teachers,mib=selected
            for command in (dict(action='phone_storage_profile',mib=mib),dict(action='storage_plan78',hours=hours,teachers=teachers)):
                FieldAction.objects.create(event=event,actor=request.user,request_id=uuid.uuid4(),digest=s.digest(command),command=command,result=dict(selected_during_creation=True))
        result=dict(state='committed',actor_id=request.user.pk,request_id=str(rid),wire_sha256=digest,event_id=str(event.pk),event=event_json(event),profile=d['profile'],phone_mib=profiles.selected(event)['mib'],server_limits_changed=False)
        FieldAction.objects.create(event=event,actor=request.user,request_id=rid,digest=digest,
            command=dict(action='event_create79',wire=raw.decode('utf8')),result=result)
        return Response(result,status=201)
