"""Student-consented, bounded raw sharing, with immutable packet receipts."""
import base64
import copy
import uuid
from datetime import timedelta
from django.db import transaction
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.exceptions import PermissionDenied
from django.conf import settings
from observations.models import Event
from gatherings.models import Membership, EventState
from fieldops import services as field
from fieldops.models import FieldAction
from fieldops import blobs, storage
from . import student_clock
from fieldops.models import OfflineCutoff
from .models import StudentShare, StudentSample, WorkReceipt


def student(event, user):
    if field.role_for(event, user) != 'student':
        raise PermissionDenied()
    return get_object_or_404(Membership, event=event, user=user, active=True, role='student')


def share_json(share):
    return {
        'id': str(share.pk), 'request_id': str(share.request.request_id),
        'member_id': share.member_id, 'channels': share.channels,
        'created_at': field.iso(share.created_at), 'expires_at': field.iso(share.expires_at),
        'stopped_at': field.iso(share.stopped_at), 'stop_reason': share.stop_reason,
        'revision': share.revision,
        'synthetic_capture': share.request.command.get('data', {}).get('synthetic_capture') is True,
    }


def cutoff(share):
    times = [(share.expires_at, 'expired')]
    if share.stopped_at:
        times.append((share.stopped_at, share.stop_reason))
    from django.db.models import Subquery
    # Fetch all authoritative cutoffs in one database snapshot. Keep the original
    # precedence when two cutoffs have the same timestamp, including replay/closure.
    target = str(share.request.request_id)
    actions = FieldAction.objects.filter(event_id=share.event_id).order_by('created_at')
    stops = actions.filter(command__action='stop_listen', command__data__request_id=target)
    responses = actions.filter(actor_id=share.member.user_id, command__action='respond_listen',
                               command__data__target=target, command__data__state__in=['stopped','declined'])
    revoked = OfflineCutoff.objects.filter(scope__in=[
        'student:'+str(share.member_id), 'user:'+str(share.member.user_id)
    ], at__gte=share.created_at).order_by('at')
    observations = Event.objects.filter(pk=share.event_id).annotate(
        closure=Subquery(EventState.objects.filter(event_id=share.event_id).values('ended_at')[:1]),
        teacher_stop=Subquery(stops.values('created_at')[:1]),
        student_stop=Subquery(responses.values('created_at')[:1]),
        revoked_at=Subquery(revoked.values('at')[:1]),
    ).values_list('closure','teacher_stop','student_stop','revoked_at').get()
    reasons = ('event_closed','teacher_stopped','student_stopped','student_authority_revoked')
    times.extend((at,reason) for at,reason in zip(observations,reasons) if at is not None)
    return min(times, key=lambda pair: pair[0])


def feed(share):
    from fieldops.profiles import selected
    end, reason = cutoff(share)
    now = timezone.now()
    active = share.member.active and share.member.role == 'student' and share.member.user.is_active
    allowed = active and now < end
    return {**share_json(share), 'allowed': allowed,
            'reason': '' if allowed else reason if active else 'membership_inactive',
            'server_time': field.iso(now), 'capture_until': field.iso(min(end, now + timedelta(seconds=10))),
            'storage_profile': selected(share.event),
            'offline_seconds': 0, 'student_batch_version': 2, 'student_clock_version': 1, 'privacy': 'student_explicit_consent',
            'pending_preserved': True}


@transaction.atomic
def command(event_id, user, raw):
    field.keys(raw, ('request_id', 'action', 'data'))
    rid = field.uid(raw['request_id'])
    event = get_object_or_404(Event.objects.select_for_update(), pk=event_id)
    role = field.role_for(event, user)
    digest = field.digest(raw)
    old = WorkReceipt.objects.filter(actor=user, request_id=rid).first()
    if old:
        if old.event_id != event.pk or old.digest != digest:
            raise field.Conflict('request_reused')
        if role == 'student' and old.share_id and old.share.member.user_id != user.pk:
            raise PermissionDenied()
        return old.result
    data = raw['data']
    before = {}
    if raw['action'] == 'start_share':
        member = student(event, user)
        field.keys(data, ('target', 'channels', 'consent'))
        field.uid(data['target'])
        if data['consent'] is not True:
            field.bad('explicit_consent_required')
        channels = data['channels']
        if not isinstance(channels, list) or not channels or any(x not in ('audio', 'location') for x in channels) or len(set(channels)) != len(channels):
            field.bad('invalid_channels')
        request = get_object_or_404(FieldAction, event=event, request_id=data['target'],
                                   command__action='listen_request', command__data__member_id=member.pk)
        if StudentShare.objects.filter(request=request, member=member).exists():
            raise field.Conflict('request_already_used')
        if field.closed(event) or field.instant(request.command['data']['expires_at']) <= timezone.now():
            raise field.Conflict('request_expired')
        if FieldAction.objects.filter(event=event, command__action='stop_listen',
                                      command__data__request_id=data['target']).exists():
            raise field.Conflict('request_stopped')
        response = FieldAction.objects.filter(event=event, actor=user, command__action='respond_listen',
                                              command__data__target=data['target']).order_by('-id').first()
        if response and response.command['data']['state'] != 'accepted':
            raise field.Conflict('request_stopped')
        if not response:
            field.command(event.pk, user, {'request_id': str(uuid.uuid5(uuid.UUID(rid), 'consent')),
                'action': 'respond_listen', 'expected_revision': 0,
                'data': {'target': data['target'], 'state': 'accepted'}})
        share = StudentShare.objects.create(
            event=event, request=request, member=member, channels=channels,
            expires_at=field.instant(request.command['data']['expires_at']))
    elif raw['action'] == 'stop_share':
        field.keys(data, ('share_id', 'reason'))
        field.text(data['reason'], 48)
        share = get_object_or_404(StudentShare.objects.select_related('member'), event=event,
                                  pk=field.uid(data['share_id']))
        if role != 'teacher' and share.member.user_id != user.pk:
            raise PermissionDenied()
        before = share_json(share)
        if share.stopped_at is None:
            share.stopped_at = timezone.now()
            share.stopped_by = user
            share.stop_reason = data['reason']
            share.revision += 1
            share.save()
    else:
        field.bad('invalid_share_action')
    result = {'request_id': rid, 'actor_id': user.pk, 'event_id': str(event.pk),
              'command_digest': digest, 'result': share_json(share)}
    WorkReceipt.objects.create(event=event, actor=user, request_id=rid, digest=digest,
                               command=raw, share=share, before=before, result=result)
    return result


def receipt(sample):
    return {'request_id': str(sample.request_id), 'packet_id': str(sample.pk),
            'share_id': str(sample.share_id), 'digest': sample.digest,
            'wire_sha256': sample.wire_sha256, 'received_at': field.iso(sample.received_at),
            'disposition': sample.disposition, 'reason': sample.reason}


def locked_share(event_id, share_id, user, signed_deposit):
    field.read_event_lock(event_id)
    from django.db.models import Exists, OuterRef
    consent = WorkReceipt.objects.filter(share_id=OuterRef('pk'),event_id=event_id,
        actor=user,actor__is_active=True,command__action='start_share')
    query = StudentShare.objects.select_for_update(of=('self',)).select_related(
        'member__user','request','event__owner').filter(Exists(consent),event_id=event_id)
    if not signed_deposit:
        query=query.filter(member__user=user,member__active=True,member__role='student').exclude(event__owner=user)
    share=get_object_or_404(query,pk=share_id)
    event=share.event
    if signed_deposit:
        # Hold a shared membership lock until the measured interval is classified.
        from django.db import connection
        if connection.vendor == 'postgresql':
            with connection.cursor() as c:
                c.execute('SELECT id FROM gatherings_membership WHERE id=%s FOR SHARE', [share.member_id])
                if not c.fetchone(): field.bad('missing_membership')
        share.member.refresh_from_db()
    return event, share


def sample_payload(row):
    if row.pcm_bytes is None:
        return blobs.field_payload(row.payload)
    return {**row.payload, 'pcm': base64.b64encode(bytes(row.pcm_bytes)).decode('ascii')}


def ingest_group(event, share, items, audio_only, owner_id):
    """Under the event/share lock, one quota reservation and one insert per group."""
    from django.db.models import Q
    import hashlib
    records = []
    ids, slots = set(), set()
    synthetic = (getattr(settings, 'SAFETY_REVIEW_SYNTHETIC', False) and
                 share.request.command.get('data', {}).get('synthetic_capture') is True and event.owner.is_staff)
    for raw, wire in items:
        if not isinstance(raw, dict):
            field.bad('invalid_student_packet')
        field.validate_packet({k:v for k,v in raw.items() if k != 'clock'}, raw.get('kind'))
        if raw['session_id'] != str(share.pk):
            field.bad('share_mismatch')
        if audio_only and raw['kind'] != 'audio':
            field.bad('audio_batch_kind')
        if raw['kind'] != 'status' and raw['kind'] not in share.channels:
            raise PermissionDenied('Channel not consented.')
        if raw['kind'] == 'audio' and raw['payload']['origin'] != ('synthetic' if synthetic else 'phone_microphone'):
            field.bad('student_audio_origin')
        slot = (raw['boot_id'], raw['sequence'])
        if raw['request_id'] in ids or slot in slots:
            raise field.Conflict('duplicate_batch_identity')
        ids.add(raw['request_id'])
        slots.add(slot)
        encoded = field.canonical(raw).encode('utf8')
        records.append((raw, wire, hashlib.sha256(encoded).hexdigest(), len(encoded)))
    existing = {str(row.request_id): row for row in StudentSample.objects.filter(share=share, request_id__in=ids)}
    new = []
    sequences_by_boot = {}
    now = timezone.now()
    boundary = None
    for raw, wire, digest, size in records:
        rid = raw['request_id']
        old = existing.get(rid)
        if old:
            if old.digest != digest:
                raise field.Conflict('request_reused')
            if audio_only and old.wire_sha256 != wire:
                raise field.Conflict('original_wire_mismatch')
            if old.pcm_bytes is not None or 'pcm_object_sha256' in old.payload or 'pcm_pack_sha256' in old.payload:
                try:
                    valid = sample_payload(old) == raw['payload']
                except OSError:
                    valid = False
                if not valid:
                    raise field.Conflict('stored_body_unverified')
            continue
        if boundary is None:
            boundary = cutoff(share)
        end, reason = boundary
        device_time = field.instant(raw['observed_at'])
        measured = device_time
        uncertainty = None
        if 'clock' in raw:
            low, high, until, uncertainty = student_clock.interval(raw, share, owner_id)
            measured = low + (high - low) / 2
            if low < share.created_at or high >= until or high > now + timedelta(seconds=2):
                disposition, reason = 'quarantined', 'clock_outside_lease'
            elif high >= end:
                disposition = 'quarantined'
                if low < end: reason = 'uncertain_'+reason[:37]
            else:
                disposition, reason = 'accepted', ''
        elif measured < share.created_at or measured > now + timedelta(seconds=5):
            disposition, reason = 'quarantined', 'clock_outside_session'
        elif measured >= end:
            disposition = 'quarantined'
        else:
            disposition, reason = 'accepted', ''
        new.append(StudentSample(share=share, request_id=rid, boot_id=raw['boot_id'], sequence=raw['sequence'],
            monotonic_ms=raw['monotonic_ms'], observed_at=measured, device_observed_at=device_time, clock_uncertainty_ms=uncertainty, received_at=now, kind=raw['kind'],
            payload=copy.deepcopy(raw['payload']), digest=digest, wire_sha256=wire, size=size,
            disposition=disposition, reason=reason))
        sequences_by_boot.setdefault(raw['boot_id'], []).append(raw['sequence'])
    if new:
        occupied = Q()
        for boot_id, sequences in sequences_by_boot.items():
            occupied |= Q(boot_id=boot_id, sequence__in=sequences)
        if StudentSample.objects.filter(occupied, share=share).exists():
            raise field.Conflict('sequence_reused')
        # Keep short PCM inside the same WAL-protected commit as its receipt.
        for row in new:
            if row.kind == 'audio':
                row.pcm_bytes = base64.b64decode(row.payload.pop('pcm'), validate=True)
        # The enclosing transaction still rolls everything back on quota failure.
        # Stage bounded database-only PCM before taking any global usage lock.
        StudentSample.objects.bulk_create(new)
        if not storage.reserve(event.pk, share.pk, sum(row.size for row in new), len(new), 'field'):
            raise field.Conflict('storage_full_preserve_pending')
        existing.update({str(row.request_id): row for row in new})
    return [receipt(existing[raw['request_id']]) for raw, _, _, _ in records]


@transaction.atomic
def ingest(event_id, share_id, user, raw, wire_sha):
    event, share = locked_share(event_id, share_id, user, isinstance(raw,dict) and 'clock' in raw)
    return ingest_group(event, share, [(raw, wire_sha)], False, user.pk)[0]


@transaction.atomic
def ingest_batch(event_id, share_id, user, items):
    from rest_framework.exceptions import ValidationError
    event, share = locked_share(event_id, share_id, user, all(isinstance(raw,dict) and 'clock' in raw for raw,_ in items))
    try:
        with transaction.atomic():
            results = ingest_group(event, share, items, True, user.pk)
        return [{**result, 'status': 'received'} for result in results]
    except (ValidationError, PermissionDenied, field.Conflict):
        # A conflicting or corrupt peer must not prevent a valid item committing.
        results = []
        for raw, wire in items:
            try:
                with transaction.atomic():
                    result = ingest_group(event, share, [(raw, wire)], True, user.pk)[0]
                results.append({**result, 'status': 'received'})
            except (ValidationError, PermissionDenied, field.Conflict) as error:
                rid = raw.get('request_id') if isinstance(raw, dict) else None
                reason = error.detail.get('code','invalid_packet') if isinstance(error.detail,dict) else 'scope_denied'
                results.append({'request_id': rid if isinstance(rid,str) and len(rid)==36 else None,
                    'wire_sha256': wire, 'status':'rejected', 'http_status':error.status_code, 'code':str(reason)})
        return results



def latest_locations(event):
    # PostgreSQL DISTINCT ON keeps the query bounded per member and preserves measured-time order.
    rows = StudentSample.objects.filter(
        share__event=event, share__member__active=True, share__member__role='student',
        share__member__user__is_active=True, kind='location', disposition='accepted'
    ).select_related('share__member__user', 'share__request').order_by('share__member_id', '-observed_at', '-received_at', '-id').distinct('share__member_id')
    now = timezone.now()
    result = []
    for row in rows:
        age = max(0, (now - row.observed_at).total_seconds())
        result.append({'member_id': row.share.member_id, 'name': row.share.member.display_name,
                       'packet_id': str(row.pk), 'observed_at': field.iso(row.observed_at),
                       'received_at': field.iso(row.received_at), 'age_seconds': age,
                       'stale': age > 30, 'collecting': feed(row.share)['allowed'], **row.payload})
    return result
