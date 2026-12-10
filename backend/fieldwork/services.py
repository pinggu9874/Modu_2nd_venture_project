"""Explicit human workflows. All mutations serialize on the existing event lock."""
import uuid
from django.db import transaction
from django.shortcuts import get_object_or_404
from django.utils import timezone
from fieldops import services as field
from fieldops.models import FieldState, FieldPacket, FieldAction
from observations.models import Event, Observation, MediaChunk
from gatherings.models import Membership, Target, Round
from operations.models import SafetyCase
from operations import services as operations
from .models import WorkItem, WorkReceipt

KINDS = ('voice_command', 'assistant_query', 'speaker', 'risk_candidate', 'activity_candidate')
FACTS = ('unresolved_cases', 'gathering_status', 'latest_positions', 'event_status')


def item_json(item):
    return {
        'id': str(item.pk), 'kind': item.kind, 'revision': item.revision,
        'state': item.state, 'data': item.data, 'result': item.result,
        'creator_id': item.creator_id, 'created_at': field.iso(item.created_at),
        'updated_at': field.iso(item.updated_at),
    }


def evidence(event, refs):
    if not isinstance(refs, list) or len(refs) > 20:
        field.bad('invalid_evidence')
    result = []
    for ref in refs:
        field.keys(ref, ('type', 'id'))
        field.uid(ref['id'])
        kind = ref['type']
        if kind == 'field':
            row = get_object_or_404(FieldPacket, pk=ref['id'], binding__session__event=event)
            measured = field.iso(row.observed_at)
            received = field.iso(row.received_at)
            uncertain = row.clock_skew
        elif kind == 'observation':
            row = get_object_or_404(Observation, pk=ref['id'], source__event=event)
            measured = field.iso(row.observed_at)
            received = field.iso(row.received_at)
            uncertain = row.clock_skew or row.observed_at is None
        elif kind == 'video':
            row = get_object_or_404(MediaChunk, pk=ref['id'], source__event=event)
            from .alignment import video_time
            result.append({**ref, 'received_at': field.iso(row.received_at), **video_time(event, row)})
            continue
        elif kind == 'student':
            from .models import StudentSample
            row = get_object_or_404(StudentSample, pk=ref['id'], share__event=event)
            measured, received = field.iso(row.observed_at), field.iso(row.received_at)
            uncertain = row.disposition != 'accepted'
        else:
            field.bad('invalid_evidence_type')
        result.append({**ref, 'observed_at': measured, 'received_at': received,
                       'time_uncertain': uncertain})
    return result


def facts(event, query):
    now = field.iso(timezone.now())
    if query == 'unresolved_cases':
        cases = SafetyCase.objects.filter(event=event).exclude(state='resolved')
        rows = list(cases.order_by('received_at')[:101])
        data = {'count': cases.count(), 'cases': [
            {'id': str(x.pk), 'member_id': x.member_id, 'state': x.state,
             'origin': x.origin, 'received_at': field.iso(x.received_at)} for x in rows[:100]
        ], 'has_more': len(rows) > 100}
    elif query == 'gathering_status':
        active = Round.objects.filter(event=event, status='open').first()
        targets = Target.objects.filter(round=active) if active else Target.objects.none()
        data = {'round_id': str(active.pk) if active else None, 'total': targets.count(),
                'responded': targets.filter(acknowledged_at__isnull=False).count(),
                'physically_confirmed': targets.filter(confirmed_at__isnull=False).count(),
                'help_requested': targets.filter(help_open=True).count()}
    elif query == 'latest_positions':
        from .sharing import latest_locations
        data = {'teachers': field.locations(event),
                'students': latest_locations(event), 'stale_after_seconds': 30}
    elif query == 'event_status':
        state = FieldState.objects.filter(event=event).first()
        data = {'closed': field.closed(event), 'mode': state.mode if state else 'preparation',
                'plan': state.plan if state else {}, 'active_students':
                Membership.objects.filter(event=event, active=True, role='student', user__is_active=True).count()}
    else:
        field.bad('unsupported_factual_query')
    return {'source': 'database_facts', 'query': query, 'as_of': now, 'facts': data}


def validate_data(event, kind, data):
    field.keys(data, ('note', 'evidence'), ('member_id', 'candidates', 'command', 'query', 'mode'))
    field.text(data['note'], 2000)
    refs = evidence(event, data['evidence'])
    member_id = data.get('member_id')
    if member_id is not None:
        field.integer(member_id, 1, 2**53-1)
        get_object_or_404(Membership, event=event, pk=member_id, role='student', active=True, user__is_active=True)
    candidates = data.get('candidates', [])
    if not isinstance(candidates, list) or len(candidates) > 50 or any(type(mid) != int for mid in candidates) or len(set(candidates)) != len(candidates):
        field.bad('invalid_candidates')
    for mid in candidates:
        field.integer(mid, 1, 2**53-1)
        get_object_or_404(Membership, event=event, pk=mid, role='student', active=True, user__is_active=True)
    if kind == 'voice_command':
        cmd = data.get('command')
        field.keys(cmd, ('action', 'data'))
        if cmd['action'] == 'open_call':
            field.keys(cmd['data'], ('member_id', 'message'))
            operations.validate({'request_id': str(uuid.uuid4()), 'action': 'open_call', **cmd['data']})
            get_object_or_404(Membership, event=event, pk=cmd['data']['member_id'], role='student', active=True, user__is_active=True)
        elif cmd['action'] in ('set_mode', 'notice', 'publish_plan'):
            field.validate_command({'request_id': str(uuid.uuid4()), 'expected_revision': 0,
                                    'action': cmd['action'], 'data': cmd['data']})
        else:
            field.bad('unsupported_explicit_command')
    elif kind == 'assistant_query':
        if data.get('query') not in (*FACTS, 'natural_language'):
            field.bad('invalid_query')
    elif kind == 'activity_candidate' and data.get('mode') not in field.MODES:
        field.bad('invalid_mode')
    return refs


def execute_item(event, user, item):
    derived = str(uuid.uuid5(item.pk, 'confirmed-execution'))
    if item.kind == 'voice_command':
        cmd = item.data['command']
        if cmd['action'] == 'open_call':
            return operations.command(event.pk, user, operations.validate({
                'request_id': derived, 'action': 'open_call', **cmd['data']}))
        state = FieldState.objects.filter(event=event).first()
        return field.command(event.pk, user, {
            'request_id': derived, 'expected_revision': state.revision if state else 0,
            'action': cmd['action'], 'data': cmd['data']})
    if item.kind == 'activity_candidate':
        state = FieldState.objects.filter(event=event).first()
        return field.command(event.pk, user, {
            'request_id': derived, 'expected_revision': state.revision if state else 0,
            'action': 'set_mode', 'data': {'mode': item.data['mode']}})
    field.bad('item_not_executable')


@transaction.atomic
def command(event_id, user, raw):
    field.keys(raw, ('request_id', 'action', 'data'))
    rid = field.uid(raw['request_id'])
    action, data = raw['action'], raw['data']
    event = get_object_or_404(Event.objects.select_for_update(), pk=event_id)
    field.teacher(event, user)
    fingerprint = field.digest(raw)
    old = WorkReceipt.objects.filter(actor=user, request_id=rid).first()
    if old:
        if old.event_id != event.pk or old.digest != fingerprint:
            raise field.Conflict('request_reused')
        return old.result
    if field.closed(event) and action not in ('cancel', 'query'):
        raise field.Conflict('event_closed')
    before = {}
    if action == 'query':
        field.keys(data, ('query',))
        result = facts(event, data['query'])
        item = None
    elif action == 'create':
        field.keys(data, ('kind', 'content'))
        kind = data['kind']
        if kind not in KINDS:
            field.bad('invalid_work_kind')
        refs = validate_data(event, kind, data['content'])
        state = 'unidentified' if kind == 'speaker' else 'proposed'
        result = {'evidence': refs, 'ai_state': 'not_connected'}
        if kind == 'assistant_query':
            if data['content']['query'] == 'natural_language':
                state = 'waiting_for_ai'
            else:
                state = 'answered'
                result = facts(event, data['content']['query'])
        item = WorkItem.objects.create(event=event, creator=user, kind=kind,
                                       state=state, data=data['content'], result=result)
        result = item_json(item)
    else:
        field.keys(data, ('item_id', 'expected_revision'), ('content', 'verified', 'reason', 'answer'))
        item = get_object_or_404(WorkItem, pk=field.uid(data['item_id']), event=event)
        field.integer(data['expected_revision'], 1, 2147483646)
        if item.revision != data['expected_revision']:
            raise field.Conflict('revision_changed')
        before = item_json(item)
        if action == 'revise':
            if item.state in ('executed', 'cancelled'):
                raise field.Conflict('terminal_work_item')
            refs = validate_data(event, item.kind, data.get('content'))
            item.data = data['content']
            item.state = 'candidate' if item.kind == 'speaker' else 'proposed'
            item.result = {'evidence': refs, 'ai_state': 'not_connected'}
        elif action == 'confirm':
            if data.get('verified') is not True:
                field.bad('human_confirmation_required')
            if item.state not in ('unidentified', 'candidate', 'proposed'):
                raise field.Conflict('invalid_transition')
            validate_data(event, item.kind, item.data)
            if item.kind == 'speaker' and item.data.get('member_id') is None:
                field.bad('speaker_member_required')
            if item.kind == 'assistant_query':
                field.bad('answer_required')
            item.state = 'confirmed'
            item.result = {**item.result, 'confirmed_by': user.pk, 'confirmed_at': field.iso(timezone.now())}
        elif action == 'execute':
            if data.get('verified') is not True or item.state != 'confirmed':
                raise field.Conflict('confirm_first')
            validate_data(event, item.kind, item.data)
            item.result = {**item.result, 'execution': execute_item(event, user, item)}
            item.state = 'executed'
        elif action == 'answer':
            if item.kind != 'assistant_query' or item.state == 'cancelled':
                raise field.Conflict('not_answerable')
            field.text(data.get('answer'), 4000)
            refs = evidence(event, item.data['evidence'])
            item.result = {'source': 'human_answer', 'answer': data['answer'],
                           'answered_by': user.pk, 'evidence': refs}
            item.state = 'answered'
        elif action == 'cancel':
            if item.state in ('executed', 'cancelled'):
                raise field.Conflict('terminal_work_item')
            field.text(data.get('reason'), 500)
            item.result = {**item.result, 'cancel_reason': data['reason']}
            item.state = 'cancelled'
        else:
            field.bad('invalid_action')
        item.revision += 1
        item.updated_at = timezone.now()
        item.save()
        result = item_json(item)
    response = {'request_id': rid, 'actor_id': user.pk, 'event_id': str(event.pk),
                'command_digest': fingerprint, 'result': result}
    WorkReceipt.objects.create(event=event, actor=user, request_id=rid, digest=fingerprint,
                               command=raw, item=item, before=before, result=response)
    return response
