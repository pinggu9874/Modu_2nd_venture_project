import hashlib,json,uuid
from django.db import transaction
from django.db.models import F
from django.utils import timezone
from rest_framework.exceptions import NotFound,ValidationError
from observations.models import Event
from observations.json_input import valid_text
from .models import Membership,Round,Target,Receipt,EventState,RosterChange
from .services import role_for,Conflict,iso

REQUIRED=('expected','late')
def target_state(t):
    return {'id':str(t.pk),'display_name':t.display_name,'disposition':t.disposition,'acknowledged_at':iso(t.acknowledged_at),'confirmed_at':iso(t.confirmed_at),'confirmed_by':t.confirmed_by_id,'help_open':t.help_open,'help_requested_at':iso(t.help_requested_at)}
def totals(rows):
    needed=[x for x in rows if x['disposition'] in REQUIRED]
    return {'total':len(rows),'required':len(needed),'confirmed':sum(bool(x['confirmed_at']) and not x.get('attendance_review_required',False) for x in needed),
            **{d:sum(x['disposition']==d for x in rows) for d in ('late','absent','departed','removed')},
            'unresolved_help':sum(x['help_open'] for x in rows)}
def can_complete(rows):
    count=totals(rows)
    return count['required']>0 and count['confirmed']==count['required'] and not any(x['help_open'] and x['disposition'] not in REQUIRED for x in rows)
def history(event,user,round_id=None):
    teacher=role_for(event,user)=='teacher'
    qs=RosterChange.objects.filter(event=event).select_related('target','member','actor').order_by('-created_at','-id')
    if round_id:qs=qs.filter(round_id=round_id)
    if not teacher:qs=qs.filter(member__user=user)
    rows=list(qs[:101]);reversed_ids=set(RosterChange.objects.filter(reverses_id__in=[x.pk for x in rows]).values_list('reverses_id',flat=True))
    return {'results':[{'id':str(x.pk),'round_id':str(x.round_id),'target_id':str(x.target_id),'display_name':x.target.display_name,'kind':x.kind,'reason':x.reason,'created_at':iso(x.created_at),
                       'before_disposition':x.before.get('correction_disposition',x.before.get('target',{}).get('disposition')),'after_disposition':x.after.get('correction_disposition',x.after['target']['disposition']),
                       'reverses':str(x.reverses_id) if x.reverses_id else None,'reversed':x.pk in reversed_ids,
                       **({'actor':x.actor.username,'before':x.before,'after':x.after} if teacher else {})} for x in rows[:100]],'truncated':len(rows)>100}
def validate(data):
    fields={'exclude_inactive':{'target_id'},'set_attendance':{'target_id','disposition'},'include_member':{'member_id'},'correct_closed':{'target_id','disposition','apply_future'},'undo_change':{'change_id'}}
    if not isinstance(data,dict) or not isinstance(data.get('action'),str) or data.get('action') not in fields:raise ValidationError({'code':'invalid_command'})
    if set(data)!={'action','request_id','expected_revision','round_id','reason','verified'}|fields[data['action']]:raise ValidationError({'code':'invalid_fields'})
    if data['verified'] is not True:raise ValidationError({'code':'verification_required'})
    if type(data['expected_revision']) is not int or not 0<=data['expected_revision']<=2147483646:raise ValidationError({'code':'invalid_revision'})
    if not valid_text(data['reason']) or not data['reason'].strip() or len(data['reason'])>300:raise ValidationError({'code':'reason_required'})
    for key in ('request_id','round_id','target_id','change_id'):
        if key in data:
            try:
                if not isinstance(data[key],str):raise ValueError()
                data[key]=str(uuid.UUID(data[key]))
            except (ValueError,TypeError,AttributeError):raise ValidationError({'code':'invalid_id'})
    if 'member_id' in data and (type(data['member_id']) is not int or data['member_id']<=0):raise ValidationError({'code':'invalid_member'})
    if 'disposition' in data and data['disposition'] not in ('expected','late','absent','departed'):raise ValidationError({'code':'invalid_disposition'})
    if 'apply_future' in data and type(data['apply_future']) is not bool:raise ValidationError({'code':'invalid_future'})
    return data

@transaction.atomic
def command(event_id,user,data):
    if not Event.objects.filter(pk=event_id).update(name=F('name')):raise NotFound()
    event=Event.objects.get(pk=event_id)
    if role_for(event,user)!='teacher':raise NotFound()
    digest=hashlib.sha256(json.dumps(data,sort_keys=True,separators=(',',':')).encode()).hexdigest()
    state,_=EventState.objects.get_or_create(event=event)
    old=Receipt.objects.filter(event=event,actor=user,request_id=data['request_id']).first()
    if old:
        if old.digest!=digest:raise Conflict('request_reused')
        return {**old.result,'replayed':True,'current_revision':state.revision}
    if state.ended_at:raise Conflict('event_closed_use_correction')
    if state.revision!=data['expected_revision']:raise Conflict('revision_conflict')
    r=Round.objects.filter(pk=data['round_id'],event=event).first()
    if not r:raise NotFound()
    action=data['action'];target=None;original=None
    if action=='include_member':
        if r.status!='open':raise Conflict('round_closed')
        member=Membership.objects.filter(pk=data['member_id'],event=event,role='student',active=True,user__is_active=True).exclude(user=event.owner).first()
        if not member:raise NotFound()
        target=r.targets.filter(member=member).first()
        if target and target.disposition!='removed' and not member.attendance_review_required:raise Conflict('already_in_round')
        if not target and r.targets.count()>=100:raise Conflict('roster_size')
        before={'member_disposition':member.disposition,'member_attendance_review_required':member.attendance_review_required,'target':target_state(target) if target else {},'existed':bool(target)}
        if not target:target=Target(round=r,member=member,display_name=member.display_name)
        target.disposition='expected';target.confirmed_at=None;target.confirmed_by=None;target.save()
        member.disposition='expected';member.save(update_fields=['disposition'])
    elif action=='undo_change':
        original=RosterChange.objects.filter(pk=data['change_id'],event=event,round=r).select_related('member','target').first()
        if not original:raise NotFound()
        if original.kind=='undo_change' or RosterChange.objects.filter(reverses=original).exists():raise Conflict('already_reversed')
        target=original.target;member=original.member
        # IDs are random, so use successful receipt order for a deterministic last edit.
        later=Receipt.objects.filter(event=event,command__member_id_for_audit=member.pk,id__gt=Receipt.objects.get(event=event,result__change_id=str(original.pk)).pk).exists()
        if later or Round.objects.filter(event=event,number__gt=r.number).exists():raise Conflict('subsequent_change')
        if r.status!='open' and original.kind!='correct_closed':raise Conflict('use_closed_correction')
        if target_state(target)!=original.after['target'] or member.disposition!=original.after['member_disposition'] or member.attendance_review_required!=original.after.get('member_attendance_review_required',False):raise Conflict('subsequent_change')
        before={'target':target_state(target),'member_disposition':member.disposition,'member_attendance_review_required':member.attendance_review_required}
        restore=original.before['target'].get('disposition','removed')
        if target.help_open and restore not in REQUIRED:raise Conflict('unresolved_help')
        if r.status=='open':
            target.disposition=restore;target.confirmed_at=None;target.confirmed_by=None;target.save()
        else:r.review_required=True;r.save(update_fields=['review_required'])
        member.disposition=original.before['member_disposition']
        member.attendance_review_required=member.attendance_review_required or original.before.get('member_attendance_review_required',False)
        member.save(update_fields=['disposition','attendance_review_required'])
    else:
        target=r.targets.select_related('member').filter(pk=data['target_id']).first()
        if not target:raise NotFound()
        member=target.member;before={'target':target_state(target),'member_disposition':member.disposition,'member_attendance_review_required':member.attendance_review_required}
        if action=='exclude_inactive':
            if r.status!='open':raise Conflict('round_closed')
            if member.active and member.role=='student' and member.user.is_active and member.user_id!=event.owner_id:raise Conflict('participation_valid')
            if target.disposition=='removed':raise Conflict('already_recorded')
            if target.help_open:raise Conflict('unresolved_help')
            target.disposition='removed';target.confirmed_at=None;target.confirmed_by=None;target.save()
        elif action=='set_attendance':
            if r.status!='open':raise Conflict('round_closed')
            if target.disposition=='removed':raise Conflict('include_first')
            if target.disposition==data['disposition'] and member.disposition==data['disposition'] and not member.attendance_review_required:raise Conflict('already_recorded')
            if target.help_open and data['disposition'] not in REQUIRED:raise Conflict('unresolved_help')
            target.disposition=data['disposition'];target.confirmed_at=None;target.confirmed_by=None;target.save()
            member.disposition=data['disposition']
            if data['disposition'] not in REQUIRED:member.attendance_review_required=False
            member.save(update_fields=['disposition','attendance_review_required'])
        elif action=='correct_closed':
            if r.status!='completed':raise Conflict('completed_round_required')
            last_receipt=Receipt.objects.filter(event=event,command__member_id_for_audit=member.pk,command__round_id=str(r.pk),result__change_id__isnull=False).order_by('-id').first()
            last_change=RosterChange.objects.filter(pk=last_receipt.result['change_id']).first() if last_receipt else None
            before['correction_disposition']=last_change.after.get('correction_disposition',target.disposition) if last_change else target.disposition
            if data['apply_future']:
                if Round.objects.filter(event=event,number__gt=r.number).exists():raise Conflict('historical_future_forbidden')
                if Target.objects.filter(round__event=event,member=member,help_open=True).exists() and data['disposition'] not in REQUIRED:raise Conflict('unresolved_help')
                member.disposition=data['disposition'];member.save(update_fields=['disposition'])
            r.review_required=True;r.save(update_fields=['review_required'])
    after={'target':target_state(target),'member_disposition':member.disposition,'member_attendance_review_required':member.attendance_review_required}
    if action=='correct_closed':after['correction_disposition']=data['disposition'];after['apply_future']=data['apply_future']
    if action=='undo_change' and r.status=='completed':
        before['correction_disposition']=original.after['correction_disposition']
        after['correction_disposition']=original.before.get('correction_disposition',target.disposition)
    change=RosterChange.objects.create(event=event,round=r,target=target,member=member,actor=user,kind=action,reason=data['reason'],before=before,after=after,reverses=original)
    state.revision+=1;state.save()
    result={'request_id':data['request_id'],'action':action,'revision':state.revision,'round_id':str(r.pk),'change_id':str(change.pk),'committed_at':iso(timezone.now()),'replayed':False}
    Receipt.objects.create(event=event,actor=user,request_id=data['request_id'],digest=digest,command={**data,'before':before,'member_id_for_audit':member.pk},result=result)
    return {**result,'current_revision':state.revision}
