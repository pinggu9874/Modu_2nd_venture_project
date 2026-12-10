import hashlib
import json
import uuid
from django.contrib.auth import get_user_model
from django.db import transaction
from django.db.models import OuterRef, Subquery
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.exceptions import NotFound, ValidationError
from observations.models import Event, Observation
from observations.services import assess, Conflict
from .models import RiskResult, Evidence, TeacherReview, ReviewReceipt, AdapterRun
from .serializers import ResultInput, ReviewInput


def fingerprint(data):
    return hashlib.sha256(json.dumps(data, sort_keys=True, default=str, allow_nan=False).encode()).hexdigest()


def save_result(event_id, actor, envelope):
    serializer = ResultInput(data=envelope)
    serializer.is_valid(raise_exception=True)
    data = serializer.validated_data
    digest = fingerprint(data)
    with transaction.atomic():
        event = get_object_or_404(Event.objects.select_for_update(), id=event_id, owner=actor)
        previous = event.risk_results.filter(request_id=data['request_id']).first()
        if previous:
            if previous.fingerprint != digest:
                raise Conflict('Result request ID already used with different content.')
            return previous, False
        rows = list(Observation.objects.select_related('source').filter(id__in=data['evidence_ids'], source__event=event))
        if len(rows) != len(data['evidence_ids']):
            raise ValidationError('Evidence must exist within the same owned event.')
        if data['adapter_version'] == 'fixture-v1' and any(r.source.kind != 'development' for r in rows):
            raise ValidationError('Fixtures may only reference development sources.')
        now = timezone.now()
        uncertainties = sorted(set(data['uncertainties']) | {'model_not_connected'} |
                               ({'fixture_only'} if data['adapter_version'] == 'fixture-v1' else set()))
        result = RiskResult.objects.create(event=event, request_id=data['request_id'], fingerprint=digest,
            origin='fixture' if data['adapter_version'] == 'fixture-v1' else 'disconnected',
            adapter_version=data['adapter_version'], state=data['state'], title=data['title'],
            explanation=data['explanation'], uncertainties=uncertainties)
        for row in rows:
            Evidence.objects.create(result=result, observation=row, snapshot={
                'source_id': str(row.source_id), 'device_label': row.source.device_label,
                'modality': row.source.modality, 'observed_at': row.observed_at.isoformat() if row.observed_at else None,
                'received_at': row.received_at.isoformat(), 'assessment': assess(row, row.source, now)})
        return result, True


TRANSITIONS = {'pending': {'reviewing'}, 'reviewing': {'reviewing', 'action_recorded', 'dismissed'},
               'action_recorded': {'reviewing'}, 'dismissed': {'reviewing'}}


def validate_review(envelope):
    # Exact commands must not accept coercion (e.g. true or "1" as a revision).
    if not isinstance(envelope, dict) or set(envelope) != {'request_id', 'expected_revision', 'state', 'note'}:
        raise ValidationError({'code': 'invalid_review_command'})
    if (not isinstance(envelope['request_id'], str) or
        type(envelope['expected_revision']) is not int or
        not isinstance(envelope['state'], str) or not isinstance(envelope['note'], str)):
        raise ValidationError({'code': 'invalid_review_command'})
    for value in (envelope['note'], envelope['state'], envelope['request_id']):
        try:
            value.encode('utf-8')
            if '\x00' in value:
                raise ValueError()
        except (UnicodeError, ValueError):
            raise ValidationError({'code': 'invalid_review_text'})
    serializer = ReviewInput(data=envelope)
    serializer.is_valid(raise_exception=True)
    return serializer.validated_data


def command_digest(envelope):
    canonical = json.dumps(envelope, sort_keys=True, separators=(',', ':'), ensure_ascii=True)
    return hashlib.sha256(canonical.encode('utf-8')).hexdigest()


def owned_result(event_id, result_id, actor):
    # Event first matches membership/closure workflows and prevents an owner
    # transfer racing the receipt lookup. Check fresh active state as well.
    if not get_user_model().objects.filter(pk=actor.pk, is_active=True).exists():
        raise NotFound()
    event = get_object_or_404(Event.objects.select_for_update(), id=event_id, owner=actor)
    return get_object_or_404(RiskResult.objects.select_for_update(), id=result_id, event=event)


def review_binding(event_id, result_id, actor, envelope, version):
    return {'version': version, 'kind': 'risk_review', 'actor_id': actor.pk,
            'event_id': str(uuid.UUID(str(event_id))), 'result_id': str(uuid.UUID(str(result_id))),
            'request_id': str(uuid.UUID(envelope['request_id'])), 'command_digest': command_digest(envelope)}


def review_outcome(event_id, result_id, actor, envelope, row, *, created=False):
    # This function is only used after current authority and raw identity checks.
    receipt = ReviewReceipt.objects.filter(review=row).first()
    query = review_binding(event_id, result_id, actor, envelope, 'risk-review-query-v043')
    confirmation = None
    if receipt:
        if row.actor_id != actor.pk or receipt.command_digest != command_digest(envelope):
            raise Conflict('Review request ID already used with different actor or exact content.')
        confirmation = {**review_binding(event_id, result_id, actor, envelope, 'risk-review-confirmation-v043'),
                        'review_id': str(row.pk), 'revision': row.revision}
    return {'state': 'committed' if receipt else 'legacy_unverifiable', 'review': review_json(row),
            'created': created, 'request_id': str(row.request_id),
            'server_time': timezone.now().isoformat(),
            'committed_at': receipt.created_at.isoformat() if receipt else None,
            'confirmation': confirmation, 'query_confirmation': query}


def add_review(event_id, result_id, actor, envelope):
    data = validate_review(envelope)
    digest = fingerprint(data)
    with transaction.atomic():
        result = owned_result(event_id, result_id, actor)
        previous = result.reviews.filter(request_id=data['request_id']).first()
        if previous:
            if previous.actor_id != actor.pk or previous.fingerprint != digest:
                raise Conflict('Review request ID already used with different content.')
            receipt = ReviewReceipt.objects.filter(review=previous).first()
            if receipt and receipt.command_digest != command_digest(envelope):
                raise Conflict('Review request ID already used with different exact content.')
            return previous, False
        latest = result.reviews.order_by('-revision').first()
        revision, state = (latest.revision, latest.state) if latest else (0, 'pending')
        if data['expected_revision'] != revision:
            raise Conflict('Review changed. Read the latest history before submitting again.')
        if revision >= 100:
            raise Conflict('Prototype review limit reached (100 entries).')
        if data['state'] not in TRANSITIONS[state]:
            raise Conflict('Start or reopen review before recording a disposition.')
        row = TeacherReview.objects.create(result=result, actor=actor, fingerprint=digest,
            revision=revision+1, **{k: v for k, v in data.items() if k != 'expected_revision'})
        ReviewReceipt.objects.create(review=row, command_digest=command_digest(envelope))
        return row, True


@transaction.atomic
def recover_review(event_id, result_id, actor, envelope):
    data = validate_review(envelope)
    result = owned_result(event_id, result_id, actor)
    previous = result.reviews.filter(request_id=data['request_id']).first()
    if previous:
        if previous.actor_id != actor.pk or previous.fingerprint != fingerprint(data):
            raise Conflict('Review request ID already used with different content.')
        return review_outcome(event_id, result_id, actor, envelope, previous)
    latest = result.reviews.order_by('-revision').first()
    revision = latest.revision if latest else 0
    ordering = ('past_revision' if revision > data['expected_revision'] else
                'revision_ahead' if revision < data['expected_revision'] else 'same_revision_unknown')
    return {'state': 'not_recorded', 'request_id': str(data['request_id']),
            'server_time': timezone.now().isoformat(), 'current_revision': revision,
            'ordering': ordering, 'confirmation': None, 'committed_at': None,
            'query_confirmation': review_binding(event_id, result_id, actor, envelope, 'risk-review-query-v043')}


def review_json(row):
    return {'id': str(row.id), 'request_id': str(row.request_id), 'revision': row.revision,
            'state': row.state, 'note': row.note, 'actor': row.actor.username, 'created_at': row.created_at.isoformat()}


def with_latest_review(queryset):
    latest = TeacherReview.objects.filter(result_id=OuterRef('pk')).order_by('-revision')
    return queryset.annotate(latest_review_state=Subquery(latest.values('state')[:1]),
                             latest_review_revision=Subquery(latest.values('revision')[:1]))


def result_json(result, detail=False):
    history = list(result.reviews.select_related('actor').order_by('revision')) if detail else None
    annotated = not detail and hasattr(result, 'latest_review_revision')
    latest = ((history[-1] if history else None) if detail else
              None if annotated else result.reviews.order_by('-revision').first())
    review_state = (result.latest_review_state or 'pending') if annotated else (latest.state if latest else 'pending')
    revision = (result.latest_review_revision or 0) if annotated else (latest.revision if latest else 0)
    data = {'schema_version': '1.0', 'id': str(result.id), 'event_id': str(result.event_id),
        'origin': result.origin, 'adapter_version': result.adapter_version, 'state': result.state,
        'title': result.title, 'explanation': result.explanation, 'uncertainties': result.uncertainties,
        'created_at': result.created_at.isoformat(), 'risk_state': 'unknown', 'model_connected': False,
        'review_state': review_state, 'revision': revision}
    if detail:
        now = timezone.now()
        data['evaluated_at'] = now.isoformat()
        data['evidence'] = []
        latest_input = Observation.objects.filter(source_id=OuterRef('observation__source_id')).order_by('-received_at', '-id')
        evidence = result.evidence.select_related('observation__source').annotate(
            latest_receipt_id=Subquery(latest_input.values('pk')[:1])).order_by('id')
        for item in evidence:
            row = item.observation
            latest_id = item.latest_receipt_id
            current = assess(row, row.source, now)
            superseded = latest_id != row.id
            if superseded:
                current['reasons'].append('superseded')
                current['input_state'] = 'unavailable'
            data['evidence'].append({'observation_id': str(row.id), 'at_result': item.snapshot,
                                     'current': current, 'superseded': superseded})
        data['reviews'] = [review_json(r) for r in history]
        try:
            run = result.adapter_run
            data['processing'] = {'id': str(run.id), 'mode': run.mode, 'scenario': run.scenario,
                'selected_at': run.selected_at.isoformat(), 'selected_inputs': run.selected_inputs}
        except AdapterRun.DoesNotExist:
            data['processing'] = None
    return data
