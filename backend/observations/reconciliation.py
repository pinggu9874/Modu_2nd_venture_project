"""Exact, owner-authorized reconciliation. Unknown is not proof of non-receipt."""
import hashlib,json
from io import BytesIO
from django.db import transaction
from django.db.models import F
from django.shortcuts import get_object_or_404
from rest_framework import serializers
from rest_framework.authentication import SessionAuthentication
from rest_framework.permissions import IsAuthenticated
from rest_framework.response import Response
from rest_framework.exceptions import ValidationError
from .models import Event,Source,Observation,ReconciliationReceipt
from .serializers import StrictSerializer,ObservationInput
from .views import InputView,BoundedJSONParser
from .services import Conflict
from .session_views import session_login

class LookupInput(StrictSerializer):
    schema_version=serializers.ChoiceField(choices=['1.0'])
    reconciliation_id=serializers.UUIDField()
    request_id=serializers.UUIDField()
    modality=serializers.ChoiceField(choices=['location','audio','video'])
    digest=serializers.RegexField(r'^[0-9a-f]{64}$',max_length=64)
    body=serializers.CharField(max_length=32768,trim_whitespace=False)

def login(request):
    response=session_login(request)
    if response.status_code==200:request.session.set_expiry(300)
    return response

class Reconcile(InputView):
    authentication_classes=[SessionAuthentication]
    permission_classes=[IsAuthenticated]
    def post(self,request,event_id,source_id):
        source=self.source(event_id,source_id) # Same owner-teacher boundary as existing input dashboard.
        s=LookupInput(data=request.data);s.is_valid(raise_exception=True);d=s.validated_data
        if d['modality']!=source.modality:raise ValidationError('Scope mismatch.')
        try:raw=d['body'].encode('utf-8')
        except UnicodeError:raise ValidationError('Invalid body encoding.')
        expected=hashlib.sha256(f"{event_id}\n{source_id}\n{source.modality}\n{d['request_id']}\n".encode()+raw).hexdigest()
        if d['digest']!=expected:raise ValidationError('Digest mismatch.')
        body=BoundedJSONParser().parse(BytesIO(raw))
        envelope=ObservationInput(data=body,context={'source':source});envelope.is_valid(raise_exception=True)
        canonical=dict(envelope.validated_data)
        if canonical['request_id']!=d['request_id']:raise ValidationError('Request identity mismatch.')
        canonical['request_id']=str(canonical['request_id']);canonical['observed_at']=canonical['observed_at'].isoformat() if canonical['observed_at'] else None
        fingerprint=hashlib.sha256(json.dumps(canonical,sort_keys=True,separators=(',',':'),allow_nan=False).encode()).hexdigest()
        request_digest=hashlib.sha256(f"reconciliation-v035\n{d['request_id']}\n{d['digest']}".encode()).hexdigest()
        with transaction.atomic():
            Event.objects.filter(pk=event_id,owner=request.user).update(name=F('name'))
            source=get_object_or_404(Source.objects.select_for_update(of=('self',)),pk=source_id,event_id=event_id,event__owner=request.user)
            old=ReconciliationReceipt.objects.filter(source=source,actor=request.user,request_id=d['reconciliation_id']).first()
            if old:
                if old.request_digest!=request_digest:raise Conflict('Reconciliation identity reused with changed content.')
                return Response(old.result)
            if ReconciliationReceipt.objects.filter(source=source).count()>=10000:raise Conflict('Reconciliation audit capacity reached; records preserved.')
            observed=Observation.objects.filter(source=source,request_id=d['request_id']).first()
            status='unknown' if observed is None else 'confirmed' if observed.fingerprint==fingerprint else 'conflict'
            result={'schema_version':'1.0','reconciliation_id':str(d['reconciliation_id']),'actor_id':str(request.user.pk),
                'event_id':str(event_id),'source_id':str(source_id),'modality':source.modality,'request_id':str(d['request_id']),
                'digest':d['digest'],'status':status,'receipt_id':str(observed.pk) if status=='confirmed' else None,
                'received_at':observed.received_at.isoformat() if status=='confirmed' else None}
            ReconciliationReceipt.objects.create(source=source,actor=request.user,request_id=d['reconciliation_id'],request_digest=request_digest,result=result)
            return Response(result)
