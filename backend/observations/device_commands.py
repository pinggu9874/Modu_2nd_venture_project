"""Atomic command receipts and read-only recovery; no bearer persistence or replay."""
import hashlib
import json
import uuid
from django.contrib.auth import get_user_model
from django.db import transaction
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.exceptions import NotFound, ValidationError
from gatherings.models import EventState
from .models import Event, Source, DeviceCredential, DeviceCommandReceipt
from .serializers import SourceInput
from .device_auth import CredentialInput, RevokeInput, issue_credential, revoke_credential, credential_json
from .services import Conflict, source_json


def invalid():
    raise ValidationError({'code': 'invalid_device_command'})


def identity(value):
    try:
        if not isinstance(value, str) or str(uuid.UUID(value)) != value:
            invalid()
        return uuid.UUID(value)
    except (ValueError, TypeError, AttributeError):
        invalid()


def validate(kind, command, source_id=None, target_id=None):
    if not isinstance(kind, str) or kind not in {'create', 'issue', 'rotate', 'revoke'} or not isinstance(command, dict):
        invalid()
    if kind == 'create':
        if source_id is not None or target_id is not None:
            invalid()
        required = {'request_id', 'device_label', 'kind', 'modality'}
        allowed = required | {'subject_ref'}
        serializer = SourceInput
    elif kind in {'issue', 'rotate'}:
        required = {'request_id', 'label'}
        allowed = required | {'ttl_minutes'}
        serializer = CredentialInput
        if 'ttl_minutes' in command and type(command['ttl_minutes']) is not int:
            invalid()
    else:
        required = allowed = {'request_id', 'reason'}
        serializer = RevokeInput
    if not required <= set(command) <= allowed:
        invalid()
    for key, value in command.items():
        if key == 'ttl_minutes':
            continue
        if not isinstance(value, str) or '\0' in value:
            invalid()
        try:
            value.encode('utf-8')
        except UnicodeError:
            invalid()
    identity(command['request_id'])
    if kind != 'create':
        if source_id is None:
            invalid()
        identity(str(source_id))
        if kind == 'issue' and target_id is not None:
            invalid()
        if kind in {'rotate', 'revoke'}:
            if target_id is None:
                invalid()
            identity(str(target_id))
    data = {k: v for k, v in command.items() if kind != 'revoke' or k != 'request_id'}
    s = serializer(data=data)
    s.is_valid(raise_exception=True)
    return s.validated_data


def digest(command):
    return hashlib.sha256(json.dumps(command, sort_keys=True, separators=(',', ':'), ensure_ascii=True).encode('utf-8')).hexdigest()


def binding(event, actor, kind, command, source_id, target_id, version):
    return {'version': version, 'actor_id': actor.pk, 'event_id': str(event.pk), 'kind': kind,
            'source_id': str(source_id) if source_id else None, 'target_id': str(target_id) if target_id else None,
            'request_id': command['request_id'], 'command_digest': digest(command)}


def locked_event(event_id, actor):
    if not get_user_model().objects.filter(pk=actor.pk, is_active=True).exists():
        raise NotFound()
    return get_object_or_404(Event.objects.select_for_update(), pk=event_id, owner_id=actor.pk)


def receipt(event, actor, kind, command, source_id, target_id):
    row = DeviceCommandReceipt.objects.filter(event=event, request_id=command['request_id']).first()
    if row and (row.actor_id != actor.pk or row.kind != kind or str(row.source_id or '') != str(source_id or '') or
                str(row.target_id or '') != str(target_id or '') or row.command_digest != digest(command)):
        raise Conflict('Device command identity or exact content differs.')
    return row


def outcome(event, actor, kind, command, source_id, target_id, row=None, state='not_recorded', reason='open'):
    query = binding(event, actor, kind, command, source_id, target_id, 'device-command-query-v045')
    proof = None
    if row:
        proof = {**binding(event, actor, kind, command, source_id, target_id, 'device-command-confirmation-v045'),
                 'receipt_id': row.pk, 'result_source_id': str(row.result_source_id),
                 'result_credential_id': str(row.result_credential_id) if row.result_credential_id else None}
    return {'state': 'committed' if row else state, 'request_id': command['request_id'],
            'server_time': timezone.now().isoformat(), 'committed_at': row.created_at.isoformat() if row else None,
            'confirmation': proof, 'query_confirmation': query,
            'retry_allowed': not row and state == 'not_recorded' and reason == 'open', 'reason': reason}


def scoped_source(event, source_id):
    return get_object_or_404(Source.objects.select_for_update(), pk=source_id, event=event)


def legacy_row(event, kind, command, source):
    if kind == 'create':
        return event.sources.filter(creation_request_id=command['request_id']).first()
    if kind in {'issue', 'rotate'}:
        return source.credentials.filter(request_id=command['request_id']).first()
    return None


def admission(event, kind, source, target_id):
    # Read-only and advisory for recovery; actual writes re-evaluate under locks.
    if kind != 'revoke' and EventState.objects.filter(event=event, ended_at__isnull=False).exists():
        return 'event_closed'
    if kind == 'create':
        return 'history_limit' if event.sources.count() >= 100 else 'open'
    if kind != 'revoke' and not source.enabled:
        return 'source_disabled'
    target = source.credentials.filter(pk=target_id).first() if target_id else None
    if kind in {'rotate', 'revoke'} and (not target or (kind == 'rotate' and target.revoked_at)):
        return 'target_unavailable'
    if kind != 'revoke' and source.credentials.count() >= 100:
        return 'history_limit'
    active = source.credentials.filter(revoked_at__isnull=True, expires_at__gt=timezone.now())
    if kind == 'rotate':
        active = active.exclude(pk=target_id)
    if kind != 'revoke' and active.exists():
        return 'active_credential'
    return 'open'


@transaction.atomic
def recover(event_id, actor, envelope):
    if not isinstance(envelope, dict) or set(envelope) != {'kind', 'source_id', 'target_id', 'command'}:
        invalid()
    kind, source_id, target_id, command = (envelope[k] for k in ('kind', 'source_id', 'target_id', 'command'))
    validate(kind, command, source_id, target_id)
    event = locked_event(event_id, actor)
    row = receipt(event, actor, kind, command, source_id, target_id)
    if row:
        return outcome(event, actor, kind, command, source_id, target_id, row)
    source = scoped_source(event, source_id) if source_id else None
    if legacy_row(event, kind, command, source):
        return outcome(event, actor, kind, command, source_id, target_id, state='legacy_unverifiable', reason='legacy_unverifiable')
    return outcome(event, actor, kind, command, source_id, target_id, reason=admission(event, kind, source, target_id))


@transaction.atomic
def execute(event_id, actor, kind, command, source_id=None, target_id=None):
    values = validate(kind, command, source_id, target_id)
    event = locked_event(event_id, actor)
    existing = receipt(event, actor, kind, command, source_id, target_id)
    if existing:
        result = source_json(existing.result_source) if kind == 'create' else {'credential': credential_json(existing.result_credential)}
        if kind in {'issue', 'rotate'}:
            result.update(token=None, created=False, token_returned_once=True)
        proof = outcome(event, actor, kind, command, source_id, target_id, existing)
        # Source-registration replay historically returns the same response.
        # Its write response clock is the commit clock; recovery has fresh time.
        if kind == 'create':
            proof['server_time'] = existing.created_at.isoformat()
        return {**result, **proof}, 200
    source = scoped_source(event, source_id) if source_id else None
    legacy = legacy_row(event, kind, command, source)
    if legacy:
        # Legacy normalized hashes never prove the raw command. Keep history as is.
        if kind == 'create':
            if any(getattr(legacy, k) != v for k, v in values.items() if k != 'request_id'):
                raise Conflict('Source request ID already used.')
            result = source_json(legacy)
        else:
            row, token, created = issue_credential(source.id, actor, command, rotate_id=target_id)
            assert not token and not created
            result = {'credential': credential_json(row), 'token': None, 'created': False, 'token_returned_once': True}
        return {**result, **outcome(event, actor, kind, command, source_id, target_id, state='legacy_unverifiable', reason='legacy_unverifiable')}, 200
    reason = admission(event, kind, source, target_id)
    if reason != 'open':
        if kind == 'create' and reason == 'history_limit':
            raise ValidationError('This prototype permits up to 100 input streams per event.')
        raise Conflict({'code': reason})
    token = None
    credential = None
    if kind == 'create':
        source = Source.objects.create(event=event, creation_request_id=values.pop('request_id'), **values)
        result = source_json(source)
    elif kind in {'issue', 'rotate'}:
        credential, token, created = issue_credential(source.pk, actor, command, rotate_id=target_id)
        assert created
        result = {'credential': credential_json(credential), 'token': token, 'created': True, 'token_returned_once': True}
    else:
        credential = revoke_credential(source.pk, target_id, actor, {'reason': command['reason']})
        result = {'credential': credential_json(credential)}
    row = DeviceCommandReceipt.objects.create(event=event, actor=actor, request_id=command['request_id'], kind=kind,
        source_id=source_id, target_id=target_id, command_digest=digest(command), result_source=source, result_credential=credential)
    proof = outcome(event, actor, kind, command, source_id, target_id, row)
    if kind == 'create':
        proof['server_time'] = row.created_at.isoformat()
    return {**result, **proof}, 200 if kind == 'revoke' else 201
