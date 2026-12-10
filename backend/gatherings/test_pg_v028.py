"""Real PostgreSQL connections: closure/enrollment contention and aborted writes."""
import copy, threading, uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import timedelta
from unittest import skipUnless
from unittest.mock import patch
from django.contrib.auth import get_user_model
from django.db import connection, connections, transaction
from django.test import TransactionTestCase
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event
from enrollment.models import Invitation, EnrollmentReceipt
from enrollment.services import issue,claim,validate as join_validate
from .models import EventState,Membership,Round,Receipt,RosterChange
from .services import command,validate

@skipUnless(connection.vendor=='postgresql','Real PostgreSQL required')
class PostgresClosureConcurrencyTests(TransactionTestCase):
    def setUp(self):
        U=get_user_model()
        self.teacher=U.objects.create_user('pg-owner')
        self.student=U.objects.create_user('pg-student')
        self.new_student=U.objects.create_user('pg-joiner')
        self.event=self.ready_event('Primary')

    def ready_event(self,name):
        e=Event.objects.create(owner=self.teacher,name=name)
        Membership.objects.create(event=e,user=self.student,role='student',display_name='Synthetic A')
        def act(action,**kw):return command(e.pk,self.teacher,validate(self.body(action,e=e,**kw)))
        rid=act('create',place='Gate',instruction='Synthetic final gathering')['round_id']
        r=Round.objects.get(pk=rid)
        act('confirm',round_id=str(r.pk),target_id=str(r.targets.get().pk))
        act('complete',round_id=str(r.pk));act('start',preparation_confirmed=True)
        return e

    def body(self,action,e=None,**kw):
        e=e or self.event;s=EventState.objects.filter(event=e).first()
        return dict(action=action,request_id=str(uuid.uuid4()),expected_revision=s.revision if s else 0,**kw)

    def post(self,path,body,actor=None):
        c=APIClient();c.raise_request_exception=False
        c.force_authenticate(get_user_model().objects.get(pk=actor or self.teacher.pk))
        r=c.post(path,copy.deepcopy(body),format='json')
        return r.status_code,getattr(r,'data',{}),dict(r.items())

    def path(self,e=None):return f'/api/gather/events/{(e or self.event).pk}/actions/'

    def race(self,jobs,repeatable=False):
        barrier=threading.Barrier(len(jobs))
        def task(job):
            connections.close_all()
            try:
                if repeatable:
                    with transaction.atomic():
                        with connection.cursor() as c:c.execute('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ')
                        EventState.objects.get(event=self.event)  # establish each snapshot
                        barrier.wait(10)
                        return self.post(*job)
                barrier.wait(10);return self.post(*job)
            finally:connections.close_all()
        with ThreadPoolExecutor(len(jobs)) as pool:return list(pool.map(task,jobs))

    def pending(self):
        d=join_validate(dict(request_id=str(uuid.uuid4()),username=self.new_student.username,display_name='Synthetic B',ttl_minutes=15,expected_event_revision=EventState.objects.get(event=self.event).revision),'issue')
        issued=issue(self.event.pk,self.teacher,d)
        b=dict(request_id=str(uuid.uuid4()),token=issued['token'])
        claimed=claim(self.new_student,join_validate(b,'claim'))
        return Invitation.objects.get(pk=claimed['invitation']['id'])

    def decision(self,inv,action):
        return (f'/api/enrollment/events/{self.event.pk}/invitations/{inv.pk}/decision/',dict(request_id=str(uuid.uuid4()),action=action,expected_revision=inv.revision,**({'physical_confirmed':True} if action=='approve' else {'reason':'Synthetic race'})))

    def test_same_close_uuid_one_receipt(self):
        b=self.body('end_event',verified=True);rows=self.race([(self.path(),b)]*2)
        self.assertEqual([r[0] for r in rows],[200,200]);self.assertEqual(sum(r[1]['replayed'] for r in rows),1)
        self.assertEqual(Receipt.objects.filter(event=self.event,command__action='end_event').count(),1)

    def test_distinct_close_one_commit(self):
        rows=self.race([(self.path(),self.body('end_event',verified=True)) for _ in range(2)])
        self.assertEqual(sorted(r[0] for r in rows),[200,409])
        self.assertEqual(Receipt.objects.filter(event=self.event,command__action='end_event').count(),1)

    def test_close_vs_approval(self):
        inv=self.pending();b=self.body('end_event',verified=True)
        rows=self.race([(self.path(),b),self.decision(inv,'approve')])
        self.assertEqual(sorted(r[0] for r in rows),[200,409])
        inv.refresh_from_db();s=EventState.objects.get(event=self.event)
        self.assertEqual(bool(s.ended_at),inv.status=='pending')
        self.assertEqual(Membership.objects.filter(event=self.event,user=self.new_student,active=True).exists(),inv.status=='approved')

    def test_close_vs_revoke(self):
        inv=self.pending();rows=self.race([(self.path(),self.body('end_event',verified=True)),self.decision(inv,'revoke')])
        self.assertEqual(rows[1][0],200);self.assertIn(rows[0][0],(200,409))
        inv.refresh_from_db();self.assertEqual(inv.status,'revoked')
        if rows[0][0]==409:self.assertEqual(self.post(self.path(),self.body('end_event',verified=True))[0],200)

    def test_close_vs_closed_round_correction(self):
        r=Round.objects.get(event=self.event);t=r.targets.get()
        b=self.body('correct_closed',round_id=str(r.pk),target_id=str(t.pk),disposition='absent',apply_future=False,reason='Synthetic correction',verified=True)
        rows=self.race([(self.path(),self.body('end_event',verified=True)),(f'/api/gather/events/{self.event.pk}/roster/actions/',b)])
        self.assertEqual(sorted(x[0] for x in rows),[200,409])
        s=EventState.objects.get(event=self.event);self.assertEqual(bool(s.ended_at),not RosterChange.objects.filter(event=self.event).exists())

    def test_post_close_corrections_preserve_original(self):
        self.assertEqual(self.post(self.path(),self.body('end_event',verified=True))[0],200)
        original=EventState.objects.get(event=self.event).closure_snapshot
        m=Membership.objects.get(event=self.event,user=self.student)
        bodies=[self.body('correct_event',member_id=m.pk,disposition=d,reason='Synthetic correction',verified=True) for d in ('absent','departed')]
        rows=self.race([(self.path(),b) for b in bodies]);self.assertEqual(sorted(x[0] for x in rows),[200,409])
        self.assertEqual(EventState.objects.get(event=self.event).closure_snapshot,original)
        self.assertEqual(Receipt.objects.filter(event=self.event,command__action='correct_event').count(),1)

    def test_two_approvals_one_membership(self):
        inv=self.pending();rows=self.race([self.decision(inv,'approve') for _ in range(2)])
        self.assertEqual(sorted(x[0] for x in rows),[200,409])
        self.assertEqual(Membership.objects.filter(event=self.event,user=self.new_student).count(),1)

    def test_approval_vs_revocation(self):
        inv=self.pending();rows=self.race([self.decision(inv,'approve'),self.decision(inv,'revoke')])
        self.assertEqual(sorted(x[0] for x in rows),[200,409])
        inv.refresh_from_db();self.assertEqual(Membership.objects.filter(event=self.event,user=self.new_student,active=True).exists(),inv.status=='approved')

    def test_same_claim_uuid_once(self):
        inv=self.pending();inv.status='issued';inv.claimed_at=None;inv.save()
        from enrollment.services import token_for
        b=dict(request_id=str(uuid.uuid4()),token=token_for(inv))
        rows=self.race([('/api/enrollment/claim/',b,self.new_student.pk)]*2)
        self.assertEqual([x[0] for x in rows],[200,200]);self.assertEqual(EnrollmentReceipt.objects.filter(actor=self.new_student,request_id=b['request_id']).count(),1)

    def test_expiry_rechecked_after_lock_wait(self):
        inv=self.pending();b=self.decision(inv,'approve');started=threading.Event()
        def task():
            connections.close_all()
            try:
                started.set();return self.post(*b)
            finally:connections.close_all()
        with ThreadPoolExecutor(1) as pool:
            with transaction.atomic():
                Event.objects.select_for_update().get(pk=self.event.pk)
                future=pool.submit(task);self.assertTrue(started.wait(5))
                Invitation.objects.filter(pk=inv.pk).update(expires_at=timezone.now()-timedelta(seconds=1))
            result=future.result(10)
        self.assertEqual(result[0],409);self.assertEqual(result[1]['code'],'invite_expired')

    def test_real_lock_timeout_returns_retryable_without_commit(self):
        b=self.body('end_event',verified=True)
        def task():
            connections.close_all()
            try:
                with connection.cursor() as c:c.execute("SET lock_timeout = '150ms'")
                return self.post(self.path(),b)
            finally:connections.close_all()
        with ThreadPoolExecutor(1) as pool:
            with transaction.atomic():
                Event.objects.select_for_update().get(pk=self.event.pk)
                result=pool.submit(task).result(10)
        self.assertEqual(result[0],503);self.assertEqual(result[1]['code'],'database_busy');self.assertEqual(result[2].get('Retry-After'),'1')
        self.assertFalse(Receipt.objects.filter(request_id=b['request_id']).exists())
        self.assertIsNone(EventState.objects.get(event=self.event).ended_at)
        self.assertEqual(self.post(self.path(),b)[0],200)

    def test_real_deadlock_one_retryable_then_same_request_recovers(self):
        other=self.ready_event('Secondary');barrier=threading.Barrier(2)
        bodies=[self.body('end_event',e=e,verified=True) for e in (other,self.event)]
        def task(args):
            own,target,b=args;connections.close_all()
            try:
                with transaction.atomic():
                    Event.objects.select_for_update().get(pk=own.pk);barrier.wait(10)
                    return self.post(self.path(target),b)
            finally:connections.close_all()
        with ThreadPoolExecutor(2) as pool:rows=list(pool.map(task,[(self.event,other,bodies[0]),(other,self.event,bodies[1])]))
        self.assertEqual(sorted(x[0] for x in rows),[200,503])
        loser=next(i for i,x in enumerate(rows) if x[0]==503)
        self.assertEqual(self.post(self.path([other,self.event][loser]),bodies[loser])[0],200)
        self.assertEqual(Receipt.objects.filter(command__action='end_event').count(),2)

    def test_real_serialization_abort_is_retryable(self):
        bodies=[self.body('end_event',verified=True) for _ in range(2)]
        rows=self.race([(self.path(),b) for b in bodies],repeatable=True)
        self.assertEqual(sorted(x[0] for x in rows),[200,503])
        self.assertEqual(Receipt.objects.filter(event=self.event,command__action='end_event').count(),1)

    def test_receipt_failure_rolls_back_closure(self):
        b=self.body('end_event',verified=True);original=EventState.objects.get(event=self.event).revision
        with patch('gatherings.services.Receipt.objects.create',side_effect=RuntimeError('synthetic audit persistence failure')):
            self.assertEqual(self.post(self.path(),b)[0],500)
        s=EventState.objects.get(event=self.event);self.assertIsNone(s.ended_at);self.assertEqual(s.revision,original)
        self.assertFalse(Receipt.objects.filter(request_id=b['request_id']).exists());self.assertEqual(self.post(self.path(),b)[0],200)

    def test_unclassified_database_failure_is_not_retryable_success(self):
        from django.db import OperationalError
        b=self.body('end_event',verified=True)
        with patch('gatherings.views.command',side_effect=OperationalError('unclassified connection failure')):
            result=self.post(self.path(),b)
        self.assertEqual(result[0],500);self.assertNotIn('Retry-After',result[2])
        self.assertFalse(Receipt.objects.filter(request_id=b['request_id']).exists())

    def test_enrollment_and_roster_real_lock_timeout(self):
        inv=self.pending();r=Round.objects.get(event=self.event)
        jobs=[self.decision(inv,'approve'),(f'/api/gather/events/{self.event.pk}/roster/actions/',self.body('correct_closed',round_id=str(r.pk),target_id=str(r.targets.get().pk),disposition='absent',apply_future=False,reason='Synthetic correction',verified=True))]
        for path,b in jobs:
            def task():
                connections.close_all()
                try:
                    with connection.cursor() as c:c.execute("SET lock_timeout='150ms'")
                    return self.post(path,b)
                finally:connections.close_all()
            with ThreadPoolExecutor(1) as pool:
                with transaction.atomic():
                    Event.objects.select_for_update().get(pk=self.event.pk)
                    result=pool.submit(task).result(10)
            self.assertEqual(result[0],503);self.assertEqual(result[1]['code'],'database_busy')
            self.assertFalse(Receipt.objects.filter(request_id=b['request_id']).exists())
            self.assertFalse(EnrollmentReceipt.objects.filter(request_id=b['request_id']).exists())
