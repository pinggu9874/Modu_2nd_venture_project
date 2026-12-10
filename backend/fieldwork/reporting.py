"""Bounded stable pagination over immutable histories and capture metadata."""
from django.db.models import Q, Count, Sum
from django.core.exceptions import ValidationError
from django.utils import timezone
from fieldops import services as field
from fieldops.models import FieldPacket, FieldAction
from observations.models import Observation, MediaChunk
from gatherings.models import Receipt as GatheringReceipt
from operations.models import SafetyAction
from .models import WorkReceipt, StudentSample


def timeline(event, params):
    allowed = {'as_of', 'before_time', 'before_key', 'limit', 'include_media'}
    if set(params) - allowed:
        field.bad('invalid_report_parameters')
    now = timezone.now()
    as_of = field.instant(params['as_of']) if params.get('as_of') else now
    if as_of > now:
        field.bad('future_report')
    try:
        limit = int(params.get('limit', 100))
    except (ValueError, TypeError):
        field.bad('invalid_limit')
    field.integer(limit, 1, 200)
    before_time = field.instant(params['before_time']) if params.get('before_time') else None
    before_key = params.get('before_key', '')
    if bool(before_time) != bool(before_key):
        field.bad('incomplete_cursor')
    field.text(before_key, 100) if before_key else None
    sources = [
        ('field_action', FieldAction.objects.filter(event=event), 'created_at'),
        ('gathering', GatheringReceipt.objects.filter(event=event), 'created_at'),
        ('case_action', SafetyAction.objects.filter(case__event=event), 'created_at'),
        ('work', WorkReceipt.objects.filter(event=event), 'committed_at'),
    ]
    if params.get('include_media', 'true') == 'true':
        sources.extend([
            ('field', FieldPacket.objects.filter(binding__session__event=event), 'received_at'),
            ('observation', Observation.objects.filter(source__event=event), 'received_at'),
            ('video', MediaChunk.objects.filter(source__event=event), 'received_at'),
            ('student', StudentSample.objects.filter(share__event=event), 'received_at'),
        ])
    rows = []
    for kind, query, time_field in sources:
        query = query.filter(**{time_field + '__lte': as_of})
        if before_time:
            # Same-timestamp rows are ordered by kind then native PK. UUIDs and
            # integer PKs have distinct stable, zero-padded key representations.
            prefix, _, cursor_id = before_key.partition(':')
            condition = Q(**{time_field + '__lt': before_time})
            if kind < prefix:
                condition |= Q(**{time_field: before_time})
            elif kind == prefix:
                try:
                    pk = query.model._meta.pk.to_python(cursor_id)
                except (ValueError, TypeError, ValidationError):
                    field.bad('invalid_cursor')
                condition |= Q(**{time_field: before_time, 'pk__lt': pk})
            query = query.filter(condition)
        for row in query.order_by('-' + time_field, '-pk')[:limit + 1]:
            pk = str(row.pk) if not isinstance(row.pk, int) else str(row.pk).zfill(20)
            item = {'key': kind + ':' + pk, 'type': kind,
                    'id': str(row.pk), 'at': field.iso(getattr(row, time_field))}
            if kind == 'field_action':
                item.update(actor_id=row.actor_id, action=row.command.get('action'), request_id=str(row.request_id))
            elif kind == 'gathering':
                item.update(actor_id=row.actor_id, action=row.command.get('action'), request_id=str(row.request_id))
            elif kind == 'case_action':
                item.update(actor_id=row.actor_id, case_id=str(row.case_id), action=row.action)
            elif kind == 'work':
                item.update(actor_id=row.actor_id, action=row.command.get('action'), request_id=str(row.request_id), digest=row.digest)
            elif kind == 'video':
                item.update(source_id=str(row.source_id), stream_id=str(row.stream_id),
                            sequence=row.sequence, frames=row.frames, terminal=row.terminal,
                            bytes=row.size, digest=row.digest, observed_at=None, time_uncertain=True)
            elif kind == 'student':
                item.update(share_id=str(row.share_id), kind=row.kind, digest=row.digest,
                            disposition=row.disposition, reason=row.reason, observed_at=field.iso(row.observed_at),
                            time_uncertain=row.disposition != 'accepted')
            elif kind == 'field':
                item.update(source_id=str(row.binding_id), kind=row.kind, digest=row.digest,
                            observed_at=field.iso(row.observed_at), time_uncertain=row.clock_skew)
            else:
                item.update(source_id=str(row.source_id), status=row.status,
                            observed_at=field.iso(row.observed_at), time_uncertain=row.clock_skew)
            rows.append(item)
    rows.sort(key=lambda x: (x['at'], x['key']), reverse=True)
    page = rows[:limit]
    cursor = {'before_time': page[-1]['at'], 'before_key': page[-1]['key']} if len(rows) > limit else None
    return {'event_id': str(event.pk), 'as_of': field.iso(as_of), 'results': page,
            'next': cursor, 'raw_media_included': False}


def statistics(event):
    from operations.models import SafetyCase
    from gatherings.models import Round, Target
    from fieldops.models import StorageUsage
    cases = SafetyCase.objects.filter(event=event)
    usage = StorageUsage.objects.filter(scope='event:' + str(event.pk)).first()
    return {
        'generated_at': field.iso(timezone.now()), 'case_states': list(cases.values('state').annotate(count=Count('pk'))),
        'case_origins': list(cases.values('origin').annotate(count=Count('pk'))),
        'round_states': list(Round.objects.filter(event=event).values('status').annotate(count=Count('pk'))),
        'student_samples': list(StudentSample.objects.filter(share__event=event).values('kind', 'disposition').annotate(count=Count('pk'), bytes=Sum('size'))),
        'logical_storage_bytes': usage.total if usage else 0,
        'ai_state': 'not_connected',
    }
