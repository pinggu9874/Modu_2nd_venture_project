"""Source-scoped bearer credentials; deliberately NOT a default DRF authenticator."""
from dataclasses import dataclass
from datetime import timedelta
import hashlib
import hmac
import json
import re
import secrets
import uuid

from django.db import transaction
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework import serializers
from rest_framework.permissions import BasePermission
from rest_framework.authentication import BaseAuthentication, get_authorization_header
from rest_framework.exceptions import AuthenticationFailed, PermissionDenied
from .models import Source, DeviceCredential, Event
from django.db.models import F
from .serializers import StrictSerializer
from .services import Conflict, ingest


class CredentialInput(StrictSerializer):
    request_id = serializers.UUIDField()
    label = serializers.CharField(max_length=80)
    ttl_minutes = serializers.IntegerField(min_value=1,max_value=1440,default=60)


class RevokeInput(StrictSerializer):
    reason = serializers.CharField(max_length=160)


def credential_json(row):
    now=timezone.now()
    return {'id':str(row.id),'source_id':str(row.source_id),'label':row.label,
            'created_at':row.created_at.isoformat(),'expires_at':row.expires_at.isoformat(),
            'revoked_at':row.revoked_at.isoformat() if row.revoked_at else None,
            'state':'revoked' if row.revoked_at else 'expired' if row.expires_at<=now else 'active',
            'revoke_reason':row.revoke_reason,'scope':'observation_write_only',
            'hardware_attested':False}


def issue_credential(source_id,owner,envelope,rotate_id=None):
    serializer=CredentialInput(data=envelope);serializer.is_valid(raise_exception=True)
    data=serializer.validated_data
    digest=hashlib.sha256(json.dumps({**data,'rotate_id':str(rotate_id) if rotate_id else None},sort_keys=True,default=str).encode()).hexdigest()
    with transaction.atomic():
        source=get_object_or_404(Source.objects.select_for_update(of=('self',)),id=source_id,event__owner=owner)
        if not owner.is_active:raise PermissionDenied('Inactive owner.')
        previous=source.credentials.filter(request_id=data['request_id']).first()
        if previous:
            if previous.request_digest!=digest:raise Conflict('Credential request ID already used.')
            return previous,None,False
        if not source.enabled:raise Conflict('Source is disabled.')
        now=timezone.now()
        if source.credentials.count()>=100:raise Conflict('Prototype credential history limit reached.')
        if rotate_id:
            old=get_object_or_404(DeviceCredential.objects.select_for_update(),id=rotate_id,source=source)
            if old.revoked_at:raise Conflict('Credential already revoked. Issue a new credential instead.')
            old.revoked_at=now;old.revoked_by=owner;old.revoke_reason='credential_rotation'
            old.save(update_fields=['revoked_at','revoked_by','revoke_reason'])
        if source.credentials.filter(revoked_at__isnull=True,expires_at__gt=now).exists():
            raise Conflict('An active credential exists. Explicitly rotate or revoke it.')
        credential_id=uuid.uuid4()
        token='sd1.'+str(credential_id)+'.'+secrets.token_urlsafe(32)
        row=DeviceCredential.objects.create(id=credential_id,source=source,issuer=owner,
            request_id=data['request_id'],request_digest=digest,label=data['label'],
            secret_digest=hashlib.sha256(token.encode()).hexdigest(),expires_at=now+timedelta(minutes=data['ttl_minutes']))
        return row,token,True


def revoke_credential(source_id,credential_id,owner,envelope):
    serializer=RevokeInput(data=envelope);serializer.is_valid(raise_exception=True)
    with transaction.atomic():
        source=get_object_or_404(Source.objects.select_for_update(of=('self',)),id=source_id,event__owner=owner)
        row=get_object_or_404(DeviceCredential.objects.select_for_update(),id=credential_id,source=source)
        if not row.revoked_at:
            row.revoked_at=timezone.now();row.revoked_by=owner;row.revoke_reason=serializer.validated_data['reason']
            row.save(update_fields=['revoked_at','revoked_by','revoke_reason'])
        return row


@dataclass(frozen=True)
class DevicePrincipal:
    credential_id: uuid.UUID
    source_id: uuid.UUID
    is_authenticated: bool = True


def eligible(row,now):
    return not row.revoked_at and row.expires_at>now and row.source.enabled and row.source.event.owner.is_active and row.issuer_id==row.source.event.owner_id


class IsDevicePrincipal(BasePermission):
    def has_permission(self, request, view):
        return isinstance(request.user, DevicePrincipal) and request.user.is_authenticated


class DeviceAuthentication(BaseAuthentication):
    def authenticate_header(self,request):return 'Device'

    def authenticate(self,request):
        header=get_authorization_header(request)
        if not header:raise AuthenticationFailed('Device credential required.')
        try:
            scheme,token=header.decode('ascii').split(' ')
            if scheme!='Device' or not re.fullmatch(r'sd1\.[0-9a-f-]{36}\.[A-Za-z0-9_-]{43}',token):raise ValueError()
            credential_id=uuid.UUID(token.split('.')[1])
        except (ValueError,UnicodeDecodeError):raise AuthenticationFailed('Invalid device credential.')
        row=DeviceCredential.objects.select_related('source__event__owner').filter(id=credential_id).first()
        digest=hashlib.sha256(token.encode()).hexdigest()
        if row is None or not hmac.compare_digest(row.secret_digest,digest) or not eligible(row,timezone.now()):
            raise AuthenticationFailed('Invalid device credential.')
        return DevicePrincipal(row.id,row.source_id),row.id


def ingest_device(principal,event_id,source_id,data):
    if principal.source_id!=source_id:raise PermissionDenied('Credential scope mismatch.')
    with transaction.atomic():
        Event.objects.filter(pk=event_id).update(name=F('name'))
        # Event -> source -> credential; closure takes the same event lock.
        source=get_object_or_404(Source.objects.select_for_update(of=('self',)).select_related('event__owner'),id=source_id,event_id=event_id)
        row=get_object_or_404(DeviceCredential.objects.select_for_update(of=('self',)).select_related('source__event__owner'),id=principal.credential_id,source=source)
        if not eligible(row,timezone.now()):raise AuthenticationFailed('Invalid device credential.')
        return ingest(source.id,source.event.owner,data,device_credential=row)
