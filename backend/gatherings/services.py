import hashlib
import json
import uuid
from django.contrib.auth import get_user_model
from django.db import transaction
from django.db.models import F
from django.utils import timezone
from rest_framework.exceptions import APIException, NotFound, ValidationError
from observations.models import Event
from observations.json_input import valid_text
from .models import Membership, EventState, Round, Target, Receipt


class Conflict(APIException):
    status_code = 409
    def __init__(self, code):
        super().__init__({'code': code})


def role_for(event, user):
    if not get_user_model().objects.filter(pk=user.pk, is_active=True).exists():
        raise NotFound()
    if event.owner_id == user.pk:
        return 'teacher'
    member = Membership.objects.filter(event=event, user=user, active=True).first()
    if member is None:
        raise NotFound()
    return member.role


def iso(v):
    return v.isoformat() if v else None


def snapshot(event, user):
    from .roster import totals,can_complete,history
    role = role_for(event, user)
    state = EventState.objects.filter(event=event).first()
    r = Round.objects.filter(event=event).order_by('-number').first()
    data = {'event_id': str(event.pk), 'name': event.name, 'role': role,
            'revision': state.revision if state else 0,
              'activity_started_at': iso(state.activity_started_at) if state else None, 'round': None, 'ended_at': iso(state.ended_at) if state else None}
    if role=='teacher':
        from .closure import summary
        data['closure'] = summary(event, state)
    if role=='teacher':
        data['eligible_members']=[{'id':m.pk,'display_name':m.display_name,'disposition':m.disposition,'attendance_review_required':m.attendance_review_required} for m in Membership.objects.filter(event=event,role='student',active=True,user__is_active=True).exclude(user=event.owner).order_by('pk')[:100]]
    data['roster_changes']=history(event,user)
    if not r:
        return data
    targets = r.targets.select_related('member').order_by('display_name','id')
    if role == 'student':
        targets = targets.filter(member__user=user, member__active=True)
        if not targets.exists():
            return data  # A late enrollee is not a target of this frozen round.
    rows = [{'id': str(t.pk), 'display_name': t.display_name, 'acknowledged_at': iso(t.acknowledged_at),
             'disposition':t.disposition,'member_id':t.member_id,
             'attendance_review_required':t.member.attendance_review_required,
             'help_open': t.help_open, 'help_requested_at': iso(t.help_requested_at),
             'confirmed_at': iso(t.confirmed_at),
             **({'confirmed_by': t.confirmed_by_id} if role == 'teacher' else {})} for t in targets]
    data['round'] = {'id': str(r.pk), 'number': r.number, 'status': r.status, 'place': r.place,
                     'instruction': r.instruction, 'created_at': iso(r.created_at), 'closed_at': iso(r.closed_at), 'targets': rows,'review_required':r.review_required}
    if role == 'teacher':
        from .workflow import mismatches
        data['roster_mismatch'] = mismatches(event, r)
        data['round']['can_complete'] = r.status=='open' and can_complete(rows) and not any(data['roster_mismatch'].values())
        data['round']['counts']=totals(rows)
        data['round']['completion_snapshot']=r.completion_snapshot
    return data


FIELDS = {'end_event': {'verified'}, 'correct_event': {'member_id','disposition','reason','verified'}, 'create': {'place','instruction'}, 'ack': {'round_id'}, 'help': {'round_id'},
          'confirm': {'round_id','target_id'}, 'undo': {'round_id','target_id','reason'},
          'resolve_help': {'round_id','target_id','reason'}, 'complete': {'round_id'},
          'cancel': {'round_id','reason'}, 'start': {'preparation_confirmed'}}


def validate(data):
    if not isinstance(data, dict) or not isinstance(data.get('action'), str) or data['action'] not in FIELDS:
        raise ValidationError({'code':'invalid_command'})
    if set(data) != {'action','request_id','expected_revision'} | FIELDS[data['action']]:
        raise ValidationError({'code':'invalid_fields'})
    if type(data['expected_revision']) is not int or not 0 <= data['expected_revision'] <= 2147483646:
        raise ValidationError({'code':'invalid_revision'})
    for key in ['request_id','round_id','target_id']:
        if key in data:
            try:
                if not isinstance(data[key], str): raise ValueError()
                data[key] = str(uuid.UUID(data[key]))
            except (ValueError, TypeError, AttributeError):
                raise ValidationError({'code':'invalid_id'})
    for key, limit in [('place',120),('instruction',500),('reason',300)]:
        if key in data and (not valid_text(data[key]) or not data[key].strip() or len(data[key])>limit):
            raise ValidationError({'code':'invalid_text'})
    if data['action'] == 'start' and data['preparation_confirmed'] is not True:
        raise ValidationError({'code':'preparation_required'})
    if data['action'] in ('end_event','correct_event') and data['verified'] is not True:
        raise ValidationError({'code':'verification_required'})
    if data['action']=='correct_event':
        if type(data['member_id']) is not int or data['member_id']<=0 or data['disposition'] not in ('expected','late','absent','departed'):
            raise ValidationError({'code':'invalid_correction'})
    return data


@transaction.atomic
def command(event_id, user, data):
    # Acquire the event write lock BEFORE reading state. SQLite serializes writes;
    # PostgreSQL UPDATE locks this event row. Roster changes must use the same lock.
    if not Event.objects.filter(pk=event_id).update(name=F('name')):
        raise NotFound()
    event = Event.objects.get(pk=event_id)
    role = role_for(event, user)
    if role != 'teacher' and data['action'] not in ('ack','help'):
        raise NotFound()
    if role != 'student' and data['action'] in ('ack','help'):
        raise NotFound()
    digest = hashlib.sha256(json.dumps(data,sort_keys=True,separators=(',',':')).encode()).hexdigest()
    old = Receipt.objects.filter(event=event,actor=user,request_id=data['request_id']).first()
    if old:
        if old.digest != digest: raise Conflict('request_reused')
        return {**old.result, 'replayed': True}
    state, _ = EventState.objects.get_or_create(event=event)
    if state.ended_at and data['action']!='correct_event': raise Conflict('event_closed')
    if state.revision != data['expected_revision']: raise Conflict('revision_conflict')
    action, now = data['action'], timezone.now()
    r, target, before = None, None, None
    if action in ('end_event','correct_event'):
        from .closure import apply
        before = apply(event, state, user, data, now)
    elif action == 'create':
        if Round.objects.filter(event=event,status='open').exists(): raise Conflict('round_open')
        if Target.objects.filter(round__event=event,help_open=True).exists(): raise Conflict('unresolved_help')
        members = list(Membership.objects.filter(event=event,role='student',active=True,user__is_active=True).exclude(user=event.owner).order_by('pk')[:101])
        if not 1 <= len(members) <= 100: raise Conflict('roster_size')
        last = Round.objects.filter(event=event).order_by('-number').first()
        r = Round.objects.create(event=event,number=last.number+1 if last else 1,place=data['place'],instruction=data['instruction'],created_by=user)
        Target.objects.bulk_create([Target(round=r,member=m,display_name=m.display_name,disposition=m.disposition) for m in members])
    elif action == 'start':
        if state.activity_started_at: raise Conflict('already_started')
        from operations.services import has_unresolved
        if has_unresolved(event): raise Conflict('unresolved_operations')
        r = Round.objects.filter(event=event).order_by('-number').first()
        if not r or r.status != 'completed': raise Conflict('gather_first')
        if r.review_required: raise Conflict('recheck_required')
        from .workflow import mismatches
        if any(mismatches(event, r).values()): raise Conflict('roster_mismatch')
        if Target.objects.filter(round__event=event,help_open=True).exists(): raise Conflict('unresolved_help')
        state.activity_started_at = now
    else:
        r = Round.objects.filter(event=event,pk=data['round_id']).first()
        if not r or (r.status != 'open' and not (action == 'resolve_help' and r.status == 'completed')): raise Conflict('round_closed')
        if action in ('ack','help'):
            target = r.targets.filter(member__user=user,member__active=True,member__role='student').first()
        elif 'target_id' in data:
            target = r.targets.filter(pk=data['target_id']).first()
        if action in ('ack','help','confirm','undo','resolve_help'):
            if not target: raise NotFound()
            before = {'acknowledged_at':iso(target.acknowledged_at),'help_open':target.help_open,
                      'confirmed_at':iso(target.confirmed_at),'confirmed_by':target.confirmed_by_id,
                      'member_disposition':target.member.disposition,
                      'member_attendance_review_required':target.member.attendance_review_required}
            if action == 'ack':
                if target.acknowledged_at: raise Conflict('already_acknowledged')
                target.acknowledged_at = now
            elif action == 'help':
                if target.help_open: raise Conflict('help_already_open')
                target.help_open, target.help_requested_at = True, now
            elif action == 'confirm':
                if target.disposition not in ('expected','late'):raise Conflict('not_required_target')
                if not target.member.active or target.member.role != 'student' or not target.member.user.is_active: raise Conflict('roster_mismatch')
                if target.confirmed_at and not target.member.attendance_review_required: raise Conflict('already_confirmed')
                target.confirmed_at, target.confirmed_by = now, user
                target.member.attendance_review_required = False
                target.member.save(update_fields=['attendance_review_required'])
            elif action == 'undo':
                if not target.confirmed_at: raise Conflict('not_confirmed')
                target.confirmed_at, target.confirmed_by = None, None
            elif action == 'resolve_help':
                if not target.help_open: raise Conflict('no_help')
                target.help_open = False
            target.save()
        elif action == 'complete':
            from .workflow import mismatches
            if any(mismatches(event, r).values()): raise Conflict('roster_mismatch')
            from .roster import target_state,can_complete,totals
            rows=[target_state(t) for t in r.targets.order_by('id')]
            if not can_complete(rows):raise Conflict('not_all_confirmed')
            r.completion_snapshot={'captured_at':iso(now),'targets':rows,'counts':totals(rows)}
            r.status, r.closed_at = 'completed', now
            r.save(update_fields=['status','closed_at','completion_snapshot'])
        elif action == 'cancel':
            if r.targets.filter(help_open=True).exists(): raise Conflict('unresolved_help')
            r.status, r.closed_at = 'cancelled', now
            r.save(update_fields=['status','closed_at'])
    state.revision += 1
    state.save()
    result = {'request_id':data['request_id'], 'action':action, 'revision':state.revision,
              'round_id':str(r.pk) if r else None, 'committed_at':iso(now), 'replayed':False}
    Receipt.objects.create(event=event,actor=user,request_id=data['request_id'],digest=digest,
                           command={**data,'before':before,**({'member_id_for_audit':target.member_id} if target else {})},result=result)
    return result
