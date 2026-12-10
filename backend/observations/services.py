import hashlib
import json
from datetime import timedelta

from django.db import transaction
from django.utils import timezone
from rest_framework.exceptions import APIException
from .models import Observation, Source, Event
from django.db.models import F
from gatherings.models import EventState

# Prototype engineering thresholds, not validated safety limits.
FRESHNESS_SECONDS = 120
FUTURE_TOLERANCE_SECONDS = 5
POLICY_VERSION = 'input-v1-120s'


class Conflict(APIException):
    status_code = 409
    default_code = 'conflict'


class EventClosed(APIException):
    status_code = 410
    default_detail = {'code': 'event_closed'}
    default_code = 'event_closed'


def ingest(source_id, producer, data, device_credential=None):
    """Validated adapter envelope -> atomic immutable storage, serialized per stream."""
    canonical = dict(data)
    canonical['request_id'] = str(data['request_id'])
    canonical['observed_at'] = data['observed_at'].isoformat() if data['observed_at'] else None
    digest = hashlib.sha256(json.dumps(canonical, sort_keys=True, separators=(',', ':'), allow_nan=False).encode()).hexdigest()
    with transaction.atomic():
        event_id = Source.objects.values_list('event_id', flat=True).get(id=source_id, event__owner=producer)
        Event.objects.filter(id=event_id).update(name=F('name'))
        source = Source.objects.select_for_update(of=('self',)).get(id=source_id, event__owner=producer)
        previous = source.observations.filter(request_id=data['request_id']).first()
        if previous:
            if previous.fingerprint != digest:
                raise Conflict('request_id was already used with different content.')
            return previous, False
        if EventState.objects.filter(event_id=source.event_id, ended_at__isnull=False).exists():
            raise EventClosed()
        if not source.enabled:
            raise Conflict('Input source is disabled.')
        now = timezone.now()
        # received_at also orders this serialized stream. A coarse/adjusted server
        # clock must not let an older success hide a newer missing/error record.
        # Keep the real wall-clock `now` for observed_at clock-skew assessment.
        last_received = source.observations.order_by('-received_at', '-id').values_list('received_at', flat=True).first()
        received = max(now, last_received + timedelta(microseconds=1)) if last_received else now
        observed = data['observed_at']
        record = Observation.objects.create(
            source=source, producer=producer, device_credential=device_credential, fingerprint=digest, received_at=received,
            clock_skew=bool(observed and observed > now + timedelta(seconds=FUTURE_TOLERANCE_SECONDS)),
            **{k: v for k, v in data.items() if k != 'schema_version'},
        )
    return record, True


def assess(record, source, now):
    reasons = []
    age = None
    if not source.enabled:
        reasons.append('source_disabled')
    if record is None:
        reasons.append('no_observation')
    else:
        if record.status != 'observed':
            reasons.append('input_missing' if record.status == 'missing' else 'input_error')
        if record.observed_at is None:
            reasons.append('unknown_observation_time')
        else:
            age = (now - record.observed_at).total_seconds()
            if record.clock_skew or age < -FUTURE_TOLERANCE_SECONDS:
                reasons.append('clock_skew')
            elif age > FRESHNESS_SECONDS:
                reasons.append('stale')
        if source.modality != 'location':
            reasons.append('media_not_verified')
    return {
        'input_state': 'unavailable' if reasons else 'available',
        'reasons': reasons,
        'age_seconds': round(max(age, 0), 3) if age is not None else None,
        'evaluated_at': now.isoformat(),
        'policy_version': POLICY_VERSION,
        'freshness_seconds': FRESHNESS_SECONDS,
        'risk_state': 'unknown',
        'risk_reason': 'model_not_connected',
    }


def source_json(source):
    return {'id': str(source.id), 'event_id': str(source.event_id), 'device_label': source.device_label,
            'kind': source.kind, 'modality': source.modality, 'subject_ref': source.subject_ref,
            'enabled': source.enabled, 'identity_assurance': 'registered_not_attested'}


def observation_json(record, source, now):
    return {
        'schema_version': '1.0', 'id': str(record.id), 'event_id': str(source.event_id),
        'source': source_json(source), 'request_id': str(record.request_id),
        'observed_at': record.observed_at.isoformat() if record.observed_at else None,
        'received_at': record.received_at.isoformat(), 'status': record.status,
        'error_code': record.error_code, 'source_confidence': record.source_confidence,
        'confidence_scope': 'producer_reported_not_safety_probability',
        'payload': record.payload, 'assessment': assess(record, source, now),
        'ingestion_channel': 'device_credential' if record.device_credential_id else 'teacher_session_or_local',
        'credential_id': str(record.device_credential_id) if record.device_credential_id else None,
    }
