"""Event closure is an operational record, not a device shutdown acknowledgement."""
from .models import Membership, Round, Target, Receipt, RosterChange
from .services import Conflict, iso
from .workflow import mismatches

def blockers(event,state):
    result=[]
    if not state or not state.activity_started_at: result.append('not_started')
    if Round.objects.filter(event=event,status='open').exists():result.append('round_open')
    if Target.objects.filter(round__event=event,help_open=True).exists():result.append('unresolved_help')
    from operations.services import has_unresolved
    if has_unresolved(event):result.append('unresolved_operations')
    last=Round.objects.filter(event=event).order_by('-number').first()
    if not last or last.status!='completed':result.append('final_gather_required')
    elif last.review_required:result.append('recheck_required')
    if last:
        m=mismatches(event,last)
        if m['invalid_targets'] or m['not_in_round']:result.append('roster_mismatch')
    return result

def corrected(event,state):
    rows=[dict(x) for x in (state.closure_snapshot or {}).get('members',[])]
    index={x['member_id']:x for x in rows}
    for rec in Receipt.objects.filter(event=event,command__action='correct_event').order_by('id'):
        index[rec.command['member_id']]['disposition']=rec.command['disposition']
    return rows

def summary(event,state):
    ended=bool(state and state.ended_at)
    corrections=list(Receipt.objects.filter(event=event,command__action='correct_event').order_by('-id')[:101])
    rows=corrected(event,state) if ended else []
    return {'ended_at':iso(state.ended_at) if ended else None,
            'blockers':[] if ended else blockers(event,state),
            'original':state.closure_snapshot if ended else None,'corrected_members':rows,
            'corrected_counts':{d:sum(x['disposition']==d for x in rows) for d in ('expected','late','absent','departed')},
            'corrections':[{'request_id':str(c.request_id),'actor_id':c.actor_id,'at':iso(c.created_at),
                 'member_id':c.command['member_id'],'before':c.command['before'],
                 'after':c.command['disposition'],'reason':c.command['reason']} for c in corrections[:100]],
            'corrections_truncated':len(corrections)>100,
            'device_shutdown_verified':False}

def apply(event,state,user,data,now):
    if data['action']=='end_event':
        failures=blockers(event,state)
        if failures:raise Conflict(failures[0])
        last=Round.objects.filter(event=event).order_by('-number').first()
        # Frozen membership, last physical roll call, and all-history counters.
        members=[{'member_id':m.pk,'display_name':m.display_name,'active':m.active,'disposition':m.disposition}
                 for m in Membership.objects.filter(event=event,role='student').exclude(user=event.owner).order_by('pk')]
        state.ended_at=now
        state.closure_snapshot={'ended_at':iso(now),'ended_by':user.pk,'revision':state.revision+1,
            'started_at':iso(state.activity_started_at),'members':members,
            'final_round_id':str(last.pk),'final_gather':last.completion_snapshot,
            'rounds':Round.objects.filter(event=event).count(),
            'completed_rounds':Round.objects.filter(event=event,status='completed').count(),
            'help_requests':Receipt.objects.filter(event=event,command__action='help').count(),
            'help_resolutions':Receipt.objects.filter(event=event,command__action='resolve_help').count(),
            'roster_corrections':RosterChange.objects.filter(event=event).count()}
        return None
    if not state.ended_at:raise Conflict('event_not_closed')
    row=next((x for x in corrected(event,state) if x['member_id']==data['member_id']),None)
    if not row:raise Conflict('member_not_in_closure')
    if row['disposition']==data['disposition']:raise Conflict('already_recorded')
    return {'disposition':row['disposition']}
