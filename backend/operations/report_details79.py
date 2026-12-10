"""Read-only event report metadata. No credentials, coordinates, or media payloads."""
from django.utils import timezone
from django.db import connection, transaction
from functools import wraps
from gatherings.models import Membership, Round
from .models import SafetyCase

LABELS={'open_sos':'학생 SOS 접수','open_call':'교사 호출','display_reported':'기기 표시 보고',
 'respond':'학생 응답','acknowledge':'교사 인지','record_action':'조치',
 'confirm_physical':'직접 확인','resolve':'사건 종료'}
STATES={'open':'미인지','acknowledged':'인지','acting':'조치 중','physically_confirmed':'직접 확인','resolved':'종료'}
DISPOSITION={'expected':'대상','late':'지각','absent':'결석','departed':'귀가','removed':'명단 해제'}

def consistent_read(view):
    @wraps(view)
    def wrapped(*args,**kwargs):
        # Production requests use a single read-only snapshot, including late
        # responses and queue proofs. Django TestCase already owns a transaction.
        if connection.in_atomic_block:return view(*args,**kwargs)
        with transaction.atomic():
            if connection.vendor=='postgresql':
                with connection.cursor() as cursor:cursor.execute('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY')
            return view(*args,**kwargs)
    return wrapped

def details(event):
    generated=timezone.now()
    members={m.user_id:m.display_name for m in Membership.objects.filter(event=event)}
    def name(user_id):return members.get(user_id,'행사 책임자' if user_id==event.owner_id else '당시 담당자')
    calls=[]
    for r in Round.objects.filter(event=event).order_by('number').prefetch_related('targets'):
        targets=list(r.targets.all());eligible=[t for t in targets if t.disposition in ('expected','late')]
        responded=sum(t.acknowledged_at is not None for t in eligible)
        calls.append(dict(number=r.number,created_at=r.created_at,closed_at=r.closed_at,
            status={'open':'진행 중','completed':'완료','cancelled':'취소'}.get(r.status,r.status),place=r.place,instruction=r.instruction,
            total=len(targets),eligible=len(eligible),responded=responded,missing=len(eligible)-responded,
            response_rate=round(responded*100/len(eligible),1) if eligible else None,
            targets=[dict(name=t.display_name,disposition=DISPOSITION.get(t.disposition,t.disposition),
                acknowledged=t.acknowledged_at,confirmed=t.confirmed_at,confirmed_by=name(t.confirmed_by_id) if t.confirmed_by_id else '',
                missing=t in eligible and t.acknowledged_at is None) for t in targets]))
    cases=[]
    for c in SafetyCase.objects.filter(event=event).select_related('member').order_by('sequence').prefetch_related('actions'):
        cases.append(dict(sequence=c.sequence,name=c.member.display_name,origin='학생 SOS' if c.origin=='student_sos' else '교사 호출',
            state=STATES.get(c.state,c.state),received_at=c.received_at,message=c.message,
            removed=c.opened_while_removed,removed_at=c.roster_removed_at,
            teacher_ack_at=c.teacher_ack_at,physical_at=c.physical_confirmed_at,resolved_at=c.resolved_at,
            steps=[dict(label=LABELS.get(a.action,a.action),at=a.created_at,actor=name(a.actor_id),note=a.note,
                response={'seen':'확인했어요','coming':'가고 있어요'}.get(a.response,a.response),
                after_end=a.after_event_end,after_resolution=a.after_case_resolution)
                for a in sorted(c.actions.all(),key=lambda x:(x.created_at,x.pk))]))
    return dict(report_generated=generated,round_details=calls,case_details=cases,
        case_count=len(cases),unresolved_count=sum(c['state']!='종료' for c in cases))
