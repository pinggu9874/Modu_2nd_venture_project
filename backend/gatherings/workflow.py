"""Read-only receipt recovery and stable, teacher-only historical views."""
import hashlib
import json
import uuid
from copy import deepcopy
from django.db.models import Q
from django.db import transaction
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.exceptions import NotFound, ValidationError
from rest_framework.response import Response
from observations.models import Event
from observations.views import InputView
from .models import Round, Receipt, Membership, EventState
from .services import role_for, Conflict, iso, validate
from . import roster
from .confirmation import confirmation


def mismatches(event, r):
    invalid = []
    for t in r.targets.select_related('member__user').order_by('display_name', 'id'):
        m = t.member
        if t.disposition != 'removed' and (not m.active or m.role != 'student' or not m.user.is_active or m.user_id == event.owner_id):
            invalid.append({'target_id': str(t.pk), 'display_name': t.display_name,
                            'help_open': t.help_open, 'code': 'participation_changed'})
        elif t.disposition != 'removed' and m.attendance_review_required:
            invalid.append({'target_id': str(t.pk), 'display_name': t.display_name,
                            'help_open': t.help_open, 'code': 'participation_recheck_required'})
    missing = Membership.objects.filter(event=event, active=True, role='student', user__is_active=True).exclude(user=event.owner).exclude(pk__in=r.targets.exclude(disposition='removed').values('member_id'))
    return {'invalid_targets': invalid, 'not_in_round': [{'member_id': m.pk, 'display_name': m.display_name} for m in missing.order_by('pk')[:100]]}


class Recovery(InputView):
    def post(self, request, event_id):
        data = request.data
        if not isinstance(data, dict) or data.get('kind') not in ('gather', 'roster', 'enrollment_issue', 'enrollment_decide'):
            raise ValidationError({'code': 'invalid_recovery'})
        kind = data['kind']
        fields = {'kind', 'command'} | ({'invitation_id'} if kind == 'enrollment_decide' else set())
        if set(data) != fields or not isinstance(data['command'], dict):
            raise ValidationError({'code': 'invalid_recovery'})
        event = get_object_or_404(Event, pk=event_id)
        role = role_for(event, request.user)
        raw = deepcopy(data['command'])
        body = deepcopy(raw)
        if kind.startswith('enrollment_'):
            from enrollment.services import validate as join_validate
            from enrollment.models import EnrollmentReceipt
            if role != 'teacher': raise NotFound()
            body = join_validate(body, 'issue' if kind == 'enrollment_issue' else 'decide')
            body['event_id'] = str(event.pk)
            if kind == 'enrollment_decide':
                try: body['invitation_id'] = str(uuid.UUID(data['invitation_id']))
                except (ValueError, TypeError, AttributeError): raise ValidationError({'code': 'invalid_id'})
            old = EnrollmentReceipt.objects.filter(actor=request.user, request_id=body['request_id']).first()
        else:
            body = (validate if kind == 'gather' else roster.validate)(body)
            student_action = kind == 'gather' and body['action'] in ('ack', 'help')
            if (student_action and role != 'student') or (not student_action and role != 'teacher'): raise NotFound()
            old = Receipt.objects.filter(event=event, actor=request.user, request_id=body['request_id']).first()
        digest = hashlib.sha256(json.dumps(body, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
        if old and old.digest != digest: raise Conflict('request_reused')
        state = EventState.objects.filter(event=event).first()
        # Never return QR tokens, original bodies, or another actor's receipt.
        return Response({'state': 'committed' if old else 'not_recorded',
                         'request_id': body['request_id'], 'server_time': iso(timezone.now()),
                         'current_revision': state.revision if state else 0,
                         'committed_at': old.result.get('committed_at') if old else None,
                         'confirmation': confirmation(request.user, event.pk, kind, raw,
                             body['invitation_id'] if kind == 'enrollment_decide' else None)})


def teacher_event(event_id, user):
    event = get_object_or_404(Event, pk=event_id)
    if role_for(event, user) != 'teacher': raise NotFound()
    return event


def cursor(request):
    raw = request.query_params.get('before')
    if raw is None: return None
    if len(raw) > 19 or not raw.isascii() or not raw.isdigit() or not 0 < int(raw) <= 9223372036854775807:
        raise ValidationError({'code': 'invalid_cursor'})
    return int(raw)


class Rounds(InputView):
    def get(self, request, event_id):
        event = teacher_event(event_id, request.user)
        qs = Round.objects.filter(event=event).order_by('-number')
        before = cursor(request)
        if before is not None: qs = qs.filter(number__lt=before)
        rows = list(qs[:21])
        return Response({'results': [{'id': str(r.pk), 'number': r.number, 'place': r.place, 'status': r.status,
                                      'closed_at': iso(r.closed_at), 'review_required': r.review_required} for r in rows[:20]],
                         'next_cursor': rows[19].number if len(rows) > 20 else None})


class RoundDetail(InputView):
    @transaction.atomic
    def get(self, request, event_id, round_id):
        event = teacher_event(event_id, request.user)
        Event.objects.select_for_update().get(pk=event.pk)
        r = get_object_or_404(Round, event=event, pk=round_id)
        return Response({'id': str(r.pk), 'number': r.number, 'place': r.place, 'instruction': r.instruction,
                         'status': r.status, 'review_required': r.review_required,
                         'completion_snapshot': r.completion_snapshot,
                         'targets': [roster.target_state(t) for t in r.targets.order_by('display_name', 'id')],
                         'corrections': roster.history(event, request.user, round_id=r.pk)})


class HistoryAudit(InputView):
    def get(self, request, event_id):
        event = teacher_event(event_id, request.user)
        qs = Receipt.objects.filter(event=event).select_related('actor').order_by('-id')
        before = cursor(request)
        if before is not None: qs = qs.filter(id__lt=before)
        term = request.query_params.get('q', '').strip()
        if len(term) > 80: raise ValidationError({'code': 'query_too_long'})
        if term: qs = qs.filter(Q(actor__username__icontains=term) | Q(command__reason__icontains=term) | Q(command__place__icontains=term) | Q(command__instruction__icontains=term))
        raw = request.query_params.get('round_id')
        if raw:
            try: rid = str(uuid.UUID(raw))
            except (ValueError, TypeError): raise ValidationError({'code': 'invalid_id'})
            get_object_or_404(Round, event=event, pk=rid)
            qs = qs.filter(result__round_id=rid)
        rows = list(qs[:51])
        return Response({'results': [{'id': r.pk, 'actor': r.actor.username, 'command': r.command, 'result': r.result, 'recorded_at': iso(r.created_at)} for r in rows[:50]],
                         'next_cursor': rows[49].pk if len(rows) > 50 else None})
