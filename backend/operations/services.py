"""Human operations: durable intake, current authority, and explicit closure.

No AI adapter, device credential, or delivery acknowledgement can resolve a case.
Every mutation takes the existing Event lock before reading entity revisions.
"""
import hashlib
import json
import uuid
from django.db import transaction
from django.db.models import F
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.exceptions import NotFound, ValidationError
from observations.models import Event, Source
from gatherings.models import EventState, Membership, Round
from gatherings.services import Conflict, iso, role_for
from .models import ParticipantSourceLink, SafetyCase, SafetyAction, OperationReceipt

CASE_ACTIONS = {'display_reported','respond','acknowledge','record_action','confirm_physical','resolve'}
STUDENT_ACTIONS = {'open_sos','display_reported','respond'}
LINK_ACTIONS = {'link_source','retire_source_link'}
FIELDS = {
    'open_sos': set(), 'open_call': {'member_id','message'},
    'display_reported': {'case_id','expected_revision'},
    'respond': {'case_id','expected_revision','response'},
    'acknowledge': {'case_id','expected_revision'},
    'record_action': {'case_id','expected_revision','action_code','note'},
    'confirm_physical': {'case_id','expected_revision','verified','note'},
    'resolve': {'case_id','expected_revision','verified','note','resolution_code'},
    'link_source': {'source_id','member_id','verified','reason'},
    'retire_source_link': {'link_id','expected_link_revision','reason'},
}
OPTIONAL = {'open_sos': {'message'}, 'open_call': {'round_id'}, 'confirm_physical': {'record_note'}}


def validate(data):
    if not isinstance(data, dict) or not isinstance(data.get('action'), str) or data['action'] not in FIELDS:
        raise ValidationError({'code':'invalid_command'})
    action = data['action']; required = {'action','request_id'} | FIELDS[action]
    if 'record_note' in data and data['record_note'] is not True:
        raise ValidationError({'code':'invalid_record_note'})
    if not required <= set(data) or not set(data) <= required | OPTIONAL.get(action,set()):
        raise ValidationError({'code':'invalid_fields'})
    data = dict(data)
    for name in ('request_id','case_id','source_id','link_id','round_id'):
        if name in data:
            try:
                if not isinstance(data[name],str): raise ValueError()
                data[name] = str(uuid.UUID(data[name]))
            except (ValueError,TypeError,AttributeError): raise ValidationError({'code':'invalid_id'})
    for name in ('expected_revision','expected_link_revision'):
        if name in data and (type(data[name]) is not int or not 1 <= data[name] <= 2147483646):
            raise ValidationError({'code':'invalid_revision'})
    if 'member_id' in data and (type(data['member_id']) is not int or not 0 < data['member_id'] <= 9223372036854775807):
        raise ValidationError({'code':'invalid_member'})
    for name,limit in [('message',500),('note',1000),('reason',300)]:
        if name in data and (not isinstance(data[name],str) or len(data[name]) > limit or (not data[name].strip() and not (action=='open_sos' and name=='message'))):
            raise ValidationError({'code':'invalid_text'})
        if name in data:
            try:
                data[name].encode('utf-8')
                if '\x00' in data[name]: raise ValueError()
            except (UnicodeError,ValueError): raise ValidationError({'code':'invalid_text'})
    if 'verified' in data and data['verified'] is not True:
        raise ValidationError({'code':'verification_required'})
    if action=='respond' and data['response'] not in ('seen','coming'):
        raise ValidationError({'code':'invalid_response'})
    if action=='record_action' and data['action_code'] not in ('checking','contacting','assisting'):
        raise ValidationError({'code':'invalid_action_code'})
    if action=='resolve' and data['resolution_code']!='directly_checked':
        raise ValidationError({'code':'physical_confirmation_required'})
    return data


def phase(state):
    return 'closed' if state and state.ended_at else 'activity' if state and state.activity_started_at else 'preparation'


def has_unresolved(event):
    return SafetyCase.objects.filter(event=event).exclude(state='resolved').exists()


def visible_cases(event,user,role):
    qs = SafetyCase.objects.filter(event=event).select_related('member__user')
    return qs if role=='teacher' else qs.filter(member__user=user)


def case_json(case):
    return {'id':str(case.pk),'event_id':str(case.event_id),'member_id':case.member_id,
        'display_name':case.member.display_name,'origin':case.origin,'state':case.state,'sequence':case.sequence,
        'revision':case.revision,'message':case.message,'stage_at_open':case.stage_at_open,
        'opened_while_removed':case.opened_while_removed,
        'roster_removed_at':iso(case.roster_removed_at),
        'physical_confirmed_by':case.physical_confirmed_by_id,
        'round_id':str(case.originating_round_id) if case.originating_round_id else None,
        'received_at':iso(case.received_at),'teacher_ack_at':iso(case.teacher_ack_at),
        'latest_action_at':iso(case.latest_action_at),'physical_confirmed_at':iso(case.physical_confirmed_at),
        'resolved_at':iso(case.resolved_at),'display_reported_at':iso(case.display_reported_at),
        'student_response_at':iso(case.student_response_at),'student_response':case.student_response,
        'response_after_event_end':case.response_after_event_end,
        'response_after_case_resolution':case.response_after_case_resolution,
        'resolution_code':case.resolution_code,'resolution_note':case.resolution_note}


def link_json(link):
    m=link.member; source=link.source
    return {'id':str(link.pk),'source_id':str(link.source_id),'member_id':link.member_id,
        'display_name':m.display_name,'device_label':source.device_label,'kind':source.kind,'modality':source.modality,
        'active':not link.ended_at and m.active and m.role=='student' and m.user.is_active and source.enabled,
        'revision':link.revision,'created_at':iso(link.created_at),'ended_at':iso(link.ended_at),
        'reason':link.reason,'end_reason':link.end_reason,'hardware_attested':False}


def action_json(action):
    return {'id':action.pk,'revision':action.case_revision,'action':action.action,'actor_id':action.actor_id,
        'at':iso(action.created_at),'note':action.note,'response':action.response,'action_code':action.action_code,
        'after_event_end':action.after_event_end,'after_case_resolution':action.after_case_resolution,
        'before':action.before,'after':action.after}


def fingerprint(event_id,data):
    raw=json.dumps({'event_id':str(event_id),**data},sort_keys=True,separators=(',',':'),ensure_ascii=True)
    return hashlib.sha256(raw.encode()).hexdigest()


def authorized(event,user,data):
    """Current actor authority before receipt replay; target eligibility afterward."""
    role=role_for(event,user); action=data['action']; case=None; link=None
    if action in STUDENT_ACTIONS:
        if role!='student': raise NotFound()
    elif role!='teacher': raise NotFound()
    if action in LINK_ACTIONS and event.owner_id!=user.pk: raise NotFound()
    if action in CASE_ACTIONS:
        case=get_object_or_404(SafetyCase.objects.select_related('member__user'),pk=data['case_id'],event=event)
        if action in STUDENT_ACTIONS and case.member.user_id!=user.pk: raise NotFound()
    if action=='retire_source_link':
        link=get_object_or_404(ParticipantSourceLink.objects.select_related('member__user','source'),pk=data['link_id'],source__event=event)
    return role,case,link


def existing(event,user,data):
    receipt=OperationReceipt.objects.filter(actor=user,request_id=data['request_id']).first()
    if receipt and receipt.request_digest!=fingerprint(event.pk,data): raise Conflict('request_reused')
    return receipt


def response(receipt,replayed=False):
    result={**receipt.result,'replayed':replayed,'case':None,'link':None}
    if receipt.case_id:
        result['case']=case_json(SafetyCase.objects.select_related('member__user').get(pk=receipt.case_id))
    if receipt.link_id:
        result['link']=link_json(ParticipantSourceLink.objects.select_related('member__user','source').get(pk=receipt.link_id))
    return result


def active_student(event,member_id):
    return get_object_or_404(Membership.objects.select_related('user'),pk=member_id,event=event,
                            active=True,role='student',user__is_active=True)


def summary(case):
    return {'state':case.state,'revision':case.revision,'student_response':case.student_response,
            'teacher_ack_at':iso(case.teacher_ack_at),'latest_action_at':iso(case.latest_action_at),
            'physical_confirmed_at':iso(case.physical_confirmed_at),'resolved_at':iso(case.resolved_at)}


def sos_membership(event_id, user):
    return get_object_or_404(Membership.objects.select_related('event').filter(
        event_id=event_id, user=user, role='student', user__is_active=True
    ).exclude(event__owner=user))


def check_removed_sos_receipt(receipt):
    # Previous participant access does not reopen cases filed before removal.
    if receipt and not receipt.case.opened_while_removed:
        raise NotFound()


@transaction.atomic
def command(event_id,user,data):
    if data['action'] == 'open_sos':
        from fieldops.services import read_event_lock
        # Closure and membership writers still take the exclusive event lock.
        # Long-running sensor inserts take a shared lock and do not serialize SOS.
        read_event_lock(event_id)
        member = sos_membership(event_id, user)
        event = member.event
        case = link = None
        state,_ = EventState.objects.select_for_update().get_or_create(event=event)
    else:
        if not Event.objects.filter(pk=event_id).update(name=F('name')):
            raise NotFound()
        event = Event.objects.get(pk=event_id)
        role,case,link = authorized(event,user,data)
        state,_ = EventState.objects.get_or_create(event=event)
    removed_sos = data['action'] == 'open_sos' and not member.active
    if removed_sos and state.ended_at:
        from .models import SosAudit
        SosAudit.objects.get_or_create(event_id=event.pk,actor=user,key=data['request_id'],kind='closed_removed_rejected')
        return {'rejected_closed_removed':True}
    old=existing(event,user,data)
    if removed_sos:
        check_removed_sos_receipt(old)
        if old:
            return {**old.result, 'replayed': True, 'case': None, 'link': None}
    if old: return response(old,True)
    action=data['action']
    if action=='confirm_physical' and data.get('record_note'):
        if case.state!='acknowledged' or case.revision!=data['expected_revision']:raise Conflict('revision_conflict')
        command(event_id,user,{'action':'record_action','request_id':str(uuid.uuid5(uuid.UUID(data['request_id']),'record_action')),
            'case_id':str(case.pk),'expected_revision':case.revision,'action_code':'checking','note':data['note']})
        case.refresh_from_db();state.refresh_from_db()
    now=timezone.now(); before={}
    if state.revision>=2147483646: raise Conflict('revision_capacity')
    if action in ('open_call','link_source') and state.ended_at: raise Conflict('event_closed')
    if action in ('open_sos','open_call'):
        if action=='open_call':
            member=active_student(event,data['member_id'])
            if member.user_id==event.owner_id: raise NotFound()
        originating=None
        if 'round_id' in data:
            originating=get_object_or_404(Round,pk=data['round_id'],event=event)
        removed_at=None
        if removed_sos:
            from enrollment.models import EnrollmentReceipt
            removal=EnrollmentReceipt.objects.filter(invitation__event=event,invitation__target=user,
                command__action='revoke',command__before__status='approved').order_by('-created_at').values_list('invitation__decided_at',flat=True)
            removed_at=removal.first()
        case=SafetyCase.objects.create(event=event,member=member,sequence=state.revision+1,
            origin='student_sos' if action=='open_sos' else 'teacher_call',opened_by=user,received_at=now,
            opened_while_removed=removed_sos,roster_removed_at=removed_at,
            stage_at_open='closed_late' if state.ended_at else phase(state),
            originating_round=originating,message=data.get('message',''))
    elif action in CASE_ACTIONS:
        if case.revision!=data['expected_revision']+int(bool(data.get('record_note'))): raise Conflict('revision_conflict')
        if case.revision>=2147483646: raise Conflict('revision_capacity')
        before=summary(case)
        if action=='display_reported':
            case.display_reported_at=now
        elif action=='respond':
            case.student_response_at=now; case.student_response=data['response']
            case.response_after_event_end=bool(state.ended_at)
            case.response_after_case_resolution=case.state=='resolved'
        elif action=='acknowledge':
            if case.state!='open': raise Conflict('already_acknowledged')
            case.teacher_ack_at=now; case.teacher_ack_by=user; case.state='acknowledged'
        elif action=='record_action':
            if case.state not in ('acknowledged','acting'): raise Conflict('acknowledge_first')
            case.latest_action_at=now; case.state='acting'
        elif action=='confirm_physical':
            if case.state!='acting': raise Conflict('action_first')
            case.physical_confirmed_at=now; case.physical_confirmed_by=user; case.state='physically_confirmed'
        elif action=='resolve':
            if case.state!='physically_confirmed' or not case.physical_confirmed_at: raise Conflict('physical_confirmation_required')
            case.resolved_at=now; case.resolved_by=user; case.resolution_code='directly_checked'
            case.resolution_note=data['note']; case.state='resolved'
        case.revision+=1; case.save()
    elif action=='link_source':
        source=get_object_or_404(Source.objects.select_for_update(),pk=data['source_id'],event=event)
        from fieldops.models import ChannelBinding
        if ChannelBinding.objects.filter(source=source).exists(): raise Conflict('source_teacher_attributed')
        member=active_student(event,data['member_id'])
        if member.user_id==event.owner_id: raise NotFound()
        if not source.enabled: raise Conflict('source_disabled')
        if ParticipantSourceLink.objects.filter(source=source).exists(): raise Conflict('source_already_linked')
        link=ParticipantSourceLink.objects.create(source=source,member=member,created_by=user,
            created_at=now,verified_at=now,reason=data['reason'])
    elif action=='retire_source_link':
        if link.revision!=data['expected_link_revision']: raise Conflict('revision_conflict')
        if link.ended_at: raise Conflict('link_already_retired')
        before=link_json(link)
        link.ended_at=now; link.ended_by=user; link.end_reason=data['reason']; link.revision+=1
        link.save(update_fields=['ended_at','ended_by','end_reason','revision'])
    if case:
        SafetyAction.objects.create(case=case,actor=user,action=action,case_revision=case.revision,created_at=now,
            note=data.get('note',data.get('message','')),response=data.get('response',''),action_code=data.get('action_code',''),
            after_event_end=bool(state.ended_at),after_case_resolution=before.get('state')=='resolved',
            before=before,after=summary(case))
    state.revision+=1; state.save(update_fields=['revision'])
    result={'request_id':data['request_id'],'action':action,'committed_at':iso(now),'event_revision':state.revision,
            'case_id':str(case.pk) if case else None,'case_revision':case.revision if case else None,
            'link_id':str(link.pk) if link else None,'link_revision':link.revision if link else None}
    receipt=OperationReceipt.objects.create(event=event,actor=user,request_id=data['request_id'],
        request_digest=fingerprint(event.pk,data),command={**data,'before':before},case=case,link=link,
        result=result,committed_at=now)
    if action=='open_sos':
        # This new case and member were created/read in this transaction.
        return {**receipt.result,'replayed':False,'case':None if removed_sos else case_json(case),'link':None}
    return response(receipt)


@transaction.atomic
def recover(event_id,user,data):
    # SELECT lock has no write side effect. It orders this authoritative primary
    # DB lookup with commands/closure, rather than making a stale replica guess.
    event=get_object_or_404(Event.objects.select_for_update(),pk=event_id)
    if data['action'] == 'open_sos':
        member = sos_membership(event_id, user)
        if not member.active and EventState.objects.filter(event=event, ended_at__isnull=False).exists():
            raise NotFound()
        receipt = existing(event, user, data)
        if not member.active:
            check_removed_sos_receipt(receipt)
        case = None
    else:
        _,case,_ = authorized(event,user,data)
        receipt = existing(event,user,data)
    ordering=None
    if case:
        expected=data['expected_revision']; current=case.revision
        reason='committed' if receipt else 'past_revision' if current>expected else 'same_revision_unknown' if current==expected else 'revision_ahead'
        ordering={'case_id':str(case.pk),'expected_revision':expected,'current_revision':current,
                  'blocked_for_new_command':not receipt and current<=expected,'reason':reason}
    return {'state':'committed' if receipt else 'not_recorded','request_id':data['request_id'],
        'server_time':iso(timezone.now()),'committed_at':iso(receipt.committed_at) if receipt else None,
        'ordering':ordering,'case_id':str(receipt.case_id) if receipt and receipt.case_id else None,
        'link_id':str(receipt.link_id) if receipt and receipt.link_id else None}
