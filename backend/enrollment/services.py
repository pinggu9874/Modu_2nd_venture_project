import base64,hashlib,hmac,json,re,uuid
from datetime import timedelta
from django.conf import settings
from django.contrib.auth import get_user_model
from django.db import transaction
from django.db.models import F, Exists, OuterRef
from django.utils import timezone
from rest_framework.exceptions import NotFound,ValidationError
from gatherings.models import Membership,EventState
from gatherings.services import role_for,Conflict,iso
from observations.models import Event
from observations.json_input import valid_text
from .models import Invitation,EnrollmentReceipt

def digest(value):return hashlib.sha256(value.encode()).hexdigest()
def token_for(inv):
    # Domain-separated, unguessable keyed token; no identity is embedded.
    secret=hmac.new(settings.SECRET_KEY.encode(),('enrollment-v1:'+str(inv.pk)).encode(),hashlib.sha256).digest()
    return 'SSJOIN1:'+str(inv.pk)+':'+base64.urlsafe_b64encode(secret).decode().rstrip('=')
def expired(inv):return inv.expires_at<=timezone.now() and inv.status in ('issued','pending')
def with_membership_active(queryset):
    members=Membership.objects.filter(event_id=OuterRef('event_id'),user_id=OuterRef('target_id'),
        active=True,role='student',join_invitation_id=OuterRef('pk'))
    return queryset.annotate(current_membership_active=Exists(members))

def public(inv,teacher=False):
    active=(inv.current_membership_active if hasattr(inv,'current_membership_active') else
            Membership.objects.filter(event_id=inv.event_id,user_id=inv.target_id,active=True,role='student',join_invitation_id=inv.pk).exists())
    data={'id':str(inv.pk),'event_id':str(inv.event_id),'event_name':inv.event.name,'display_name':inv.display_name,
          'status':'expired' if expired(inv) else inv.status,'revision':inv.revision,'expires_at':iso(inv.expires_at),
          'claimed_at':iso(inv.claimed_at),'approved_at':iso(inv.approved_at),'decided_at':iso(inv.decided_at),
          'reason':inv.reason,'membership_active':active,'verification_label':inv.pk.hex[:4].upper()+'-'+inv.pk.hex[-4:].upper()}
    if teacher:data['username']=inv.target.username
    return data
def lock_event(event_id):
    if not Event.objects.filter(pk=event_id).update(name=F('name')):raise NotFound()
    return Event.objects.get(pk=event_id)
def teacher(event,user):
    if role_for(event,user)!='teacher':raise NotFound()
def bump(event):
    state,_=EventState.objects.get_or_create(event=event);state.revision+=1;state.save();return state.revision
def fingerprint(data):return digest(json.dumps(data,sort_keys=True,separators=(',',':')))
def existing(user,data):
    row=EnrollmentReceipt.objects.filter(actor=user,request_id=data['request_id']).select_related('invitation').first()
    if row and row.digest!=fingerprint(data):raise Conflict('request_reused')
    return row
def response(inv,receipt,replayed=False,issue=False):
    result={'receipt':{**receipt.result,'replayed':replayed},'invitation':public(inv,teacher=issue)}
    if issue:
        token=token_for(inv)
        result['token']=token if inv.status=='issued' and not expired(inv) and hmac.compare_digest(digest(token),inv.token_hash) else None
    return result
def record(inv,user,data,before=None,extra=None):
    # No raw token in persistence. Replay digest is a hash of the request.
    saved={k:v for k,v in data.items() if k!='token'}
    result={'request_id':data['request_id'],'action':data['action'],'invitation_id':str(inv.pk),'revision':inv.revision,'committed_at':iso(timezone.now()),**(extra or {})}
    return EnrollmentReceipt.objects.create(actor=user,request_id=data['request_id'],invitation=inv,digest=fingerprint(data),command={**saved,'before':before},result=result)
def validate(data,kind):
    fields={'issue':{'request_id','username','display_name','ttl_minutes','expected_event_revision'},
            'claim':{'request_id','token'},
            'decide':{'request_id','action','expected_revision'}}
    if not isinstance(data,dict):raise ValidationError({'code':'invalid_fields'})
    wanted=fields[kind]
    if kind=='decide':
        if data.get('action') not in ('approve','reject','revoke','reissue'):raise ValidationError({'code':'invalid_action'})
        wanted=wanted|({'physical_confirmed'} if data['action']=='approve' else {'reason'})
    if set(data)!=wanted:raise ValidationError({'code':'invalid_fields'})
    try:
        if not isinstance(data['request_id'],str):raise ValueError()
        data['request_id']=str(uuid.UUID(data['request_id']))
    except (ValueError,TypeError,AttributeError):raise ValidationError({'code':'invalid_id'})
    for key in ['expected_event_revision','expected_revision']:
        if key in data and (type(data[key]) is not int or not 0<=data[key]<=2147483646):raise ValidationError({'code':'invalid_revision'})
    for key,limit in [('username',150),('display_name',80),('reason',300),('token',100)]:
        if key in data and (not valid_text(data[key]) or not data[key].strip() or len(data[key])>limit):raise ValidationError({'code':'invalid_text'})
    if kind=='issue' and (type(data['ttl_minutes']) is not int or not 1<=data['ttl_minutes']<=60):raise ValidationError({'code':'invalid_expiry'})
    if kind=='decide' and data['action']=='approve' and data['physical_confirmed'] is not True:raise ValidationError({'code':'physical_confirmation_required'})
    return {**data,**({'action':kind} if kind!='decide' else {})}

@transaction.atomic
def issue(event_id,user,data):
    event=lock_event(event_id);teacher(event,user)
    data={**data,'event_id':str(event.pk)};old=existing(user,data)
    if old:
        inv=Invitation.objects.get(pk=old.invitation_id)
        return response(inv,old,True,True)
    state,_=EventState.objects.get_or_create(event=event)
    if state.ended_at:raise Conflict('event_closed')
    if state.revision!=data['expected_event_revision']:raise Conflict('revision_conflict')
    target=get_user_model().objects.filter(username=data['username'],is_active=True,is_staff=False,is_superuser=False).first()
    if not target or target.pk==event.owner_id:raise ValidationError({'code':'student_account_required'})
    member=Membership.objects.filter(event=event,user=target).first()
    if member and (member.active or member.role=='teacher'):raise Conflict('already_member')
    if Invitation.objects.filter(event=event,target=target,status__in=['issued','pending','approved']).exists():raise Conflict('invite_exists')
    if Invitation.objects.filter(event=event,status__in=['issued','pending','approved']).count()>=100:raise Conflict('invite_limit')
    inv=Invitation(event=event,target=target,issuer=user,display_name=data['display_name'],expires_at=timezone.now()+timedelta(minutes=10))
    inv.token_hash=digest(token_for(inv));inv.save();v=bump(event)
    return response(inv,record(inv,user,data,extra={'event_revision':v}),issue=True)

def preview(user,token):
    if not isinstance(token,str):raise NotFound()
    match=re.fullmatch(r'SSJOIN1:([0-9a-f-]{36}):([A-Za-z0-9_-]{43})',token)
    if not match:raise NotFound()
    try:inv_id=uuid.UUID(match[1])
    except ValueError:raise NotFound()
    inv=Invitation.objects.select_related('event').filter(pk=inv_id,target=user,target__is_active=True).first()
    if not inv or not hmac.compare_digest(token_for(inv),token) or not hmac.compare_digest(inv.token_hash,digest(token)):raise NotFound()
    if inv.status!='issued':raise Conflict('invite_used')
    if expired(inv):raise Conflict('invite_expired')
    if EventState.objects.filter(event_id=inv.event_id,ended_at__isnull=False).exists():raise Conflict('event_closed')
    return {'event_id':str(inv.event_id),'event_name':inv.event.name}

@transaction.atomic
def claim(user,data,event_id=None):
    token=data['token'];match=re.fullmatch(r'SSJOIN1:([0-9a-f-]{36}):([A-Za-z0-9_-]{43})',token)
    if not match:raise NotFound()
    try:inv_id=uuid.UUID(match[1])
    except ValueError:raise NotFound()
    hint=Invitation.objects.filter(pk=inv_id).values('event_id').first()
    if not hint or (event_id is not None and str(hint['event_id'])!=str(event_id)):raise NotFound()
    event=lock_event(hint['event_id']);inv=Invitation.objects.select_related('target','event').get(pk=inv_id)
    if inv.target_id!=user.pk or not get_user_model().objects.filter(pk=user.pk,is_active=True).exists() or not hmac.compare_digest(inv.token_hash,digest(token)) or not hmac.compare_digest(token_for(inv),token):raise NotFound()
    if inv.status in ('revoked','rejected'):raise Conflict('invite_unavailable')
    old=existing(user,data)
    if old:return response(inv,old,True)
    if EventState.objects.filter(event=event,ended_at__isnull=False).exists():raise Conflict('event_closed')
    if expired(inv):raise Conflict('invite_expired')
    if inv.status!='issued':raise Conflict('invite_used')
    inv.status='pending';inv.claimed_at=timezone.now();inv.revision+=1;inv.save();v=bump(event)
    return response(inv,record(inv,user,data,before={'status':'issued'},extra={'event_revision':v}))

@transaction.atomic
def decide(event_id,inv_id,user,data):
    event=lock_event(event_id);teacher(event,user)
    inv=Invitation.objects.select_related('target','event').filter(pk=inv_id,event=event).first()
    if not inv:raise NotFound()
    data={**data,'event_id':str(event.pk),'invitation_id':str(inv.pk)};old=existing(user,data)
    if old:
        current=Invitation.objects.get(pk=old.invitation_id)
        return response(current,old,True,data['action']=='reissue')
    if data['action']!='revoke' and EventState.objects.filter(event=event,ended_at__isnull=False).exists():raise Conflict('event_closed')
    if data['expected_revision']!=inv.revision:raise Conflict('revision_conflict')
    action=data['action'];now=timezone.now();before={'status':inv.status,'revision':inv.revision};extra={}
    if action=='approve':
        if inv.status!='pending':raise Conflict('not_pending')
        if expired(inv):raise Conflict('invite_expired')
        if not inv.target.is_active or inv.target.is_staff or inv.target.is_superuser:raise Conflict('student_account_required')
        member=Membership.objects.filter(event=event,user=inv.target).first()
        if member and (member.active or member.role=='teacher'):raise Conflict('already_member')
        if Membership.objects.filter(event=event,role='student',active=True).count()>=100:raise Conflict('roster_size')
        before['membership']={'id':member.pk,'active':member.active,'disposition':member.disposition,'attendance_review_required':member.attendance_review_required} if member else None
        # Reapproval is a new participation decision, never an inheritance of a
        # previous absence/departure or a previous round's physical confirmation.
        member,_=Membership.objects.update_or_create(event=event,user=inv.target,defaults={'role':'student','active':True,'display_name':inv.display_name,'join_invitation_id':inv.pk,'disposition':'expected','attendance_review_required':True})
        extra['membership']={'id':member.pk,'active':member.active,'disposition':member.disposition,'attendance_review_required':member.attendance_review_required}
        inv.status='approved';inv.approved_at=now
    elif action=='reject':
        if inv.status!='pending':raise Conflict('not_pending')
        inv.status='rejected';inv.reason=data['reason']
    elif action in ('revoke','reissue'):
        if inv.status not in (('issued','pending') if action=='reissue' else ('issued','pending','approved')):raise Conflict('invite_unavailable')
        Membership.objects.filter(event=event,user=inv.target,role='student',join_invitation_id=inv.pk).update(active=False,join_invitation_id=None)
        inv.status='revoked';inv.reason=data['reason']
    inv.revision+=1;inv.decided_by=user;inv.decided_at=now;inv.save();v=bump(event)
    if action=='reissue':
        fresh=Invitation(event=event,target=inv.target,display_name=inv.display_name,issuer=user,expires_at=now+timedelta(minutes=10))
        fresh.token_hash=digest(token_for(fresh));fresh.save()
        return response(fresh,record(fresh,user,data,before=before,extra={'event_revision':v}),issue=True)
    return response(inv,record(inv,user,data,before=before,extra={'event_revision':v,**extra}))
