"""Home-only PostgreSQL row-lock verification; SQLite skips are not passes."""
import uuid, threading
from concurrent.futures import ThreadPoolExecutor
from unittest import skipUnless
from django.db import connection, connections
from django.contrib.auth import get_user_model
from django.test import TransactionTestCase
from rest_framework.test import APIClient
from observations.models import Event
from .models import Membership,Round,Target,Receipt,EventState,RosterChange

@skipUnless(connection.vendor=='postgresql','Home PostgreSQL row-lock verification; NOT RUN on SQLite')
class RosterPostgresConcurrencyTests(TransactionTestCase):
    def setUp(self):
        U=get_user_model();self.teacher=U.objects.create_user('pg-teacher');student=U.objects.create_user('pg-student')
        self.event=Event.objects.create(owner=self.teacher,name='Synthetic PG roster')
        member=Membership.objects.create(event=self.event,user=student,role='student',display_name='Synthetic Student')
        self.round=Round.objects.create(event=self.event,number=1,place='Gate',instruction='Meet',created_by=self.teacher)
        self.target=Target.objects.create(round=self.round,member=member,display_name=member.display_name)
        EventState.objects.create(event=self.event,revision=1);self.base=f'/api/gather/events/{self.event.pk}/'
    def data(self,action='set_attendance',**extra):
        return {'action':action,'request_id':str(uuid.uuid4()),'expected_revision':EventState.objects.get(event=self.event).revision,'round_id':str(self.round.pk),'reason':'PG synthetic correction','verified':True,**({'target_id':str(self.target.pk),'disposition':'absent'} if action=='set_attendance' else {}),**extra}
    def post(self,path,data):
        c=APIClient();c.force_authenticate(get_user_model().objects.get(pk=self.teacher.pk));return c.post(self.base+path,data,format='json')
    def race(self,jobs):
        barrier=threading.Barrier(2)
        def worker(job):
            connections.close_all()
            try:barrier.wait(timeout=10);r=self.post(*job);return r.status_code,r.data
            finally:connections.close_all()
        with ThreadPoolExecutor(2) as pool:return list(pool.map(worker,jobs))
    def test_identical_request_replays_once(self):
        d=self.data();rows=self.race([('roster/actions/',d)]*2)
        self.assertEqual([r[0] for r in rows],[200,200]);self.assertEqual(RosterChange.objects.count(),1);self.assertEqual(Receipt.objects.count(),1)
    def test_competing_edits_only_one_revision(self):
        rows=self.race([('roster/actions/',self.data()),('roster/actions/',self.data(disposition='late'))])
        self.assertEqual(sorted(r[0] for r in rows),[200,409]);self.assertEqual(EventState.objects.get(event=self.event).revision,2)
    def test_completion_vs_correction_atomic(self):
        from django.utils import timezone
        self.target.confirmed_at=timezone.now();self.target.confirmed_by=self.teacher;self.target.save()
        done={'action':'complete','request_id':str(uuid.uuid4()),'expected_revision':1,'round_id':str(self.round.pk)}
        rows=self.race([('actions/',done),('roster/actions/',self.data())]);self.assertEqual(sorted(r[0] for r in rows),[200,409])
        self.round.refresh_from_db();self.target.refresh_from_db()
        if self.round.status=='completed':self.assertEqual(self.round.completion_snapshot['counts']['confirmed'],1);self.assertEqual(self.target.disposition,'expected')
        else:self.assertIsNone(self.round.completion_snapshot);self.assertEqual(self.target.disposition,'absent')
    def test_undo_vs_new_edit_one_commit(self):
        first=self.post('roster/actions/',self.data());self.assertEqual(first.status_code,200)
        rows=self.race([('roster/actions/',self.data('undo_change',change_id=first.data['change_id'])),('roster/actions/',self.data(disposition='late'))])
        self.assertEqual(sorted(r[0] for r in rows),[200,409]);self.assertEqual(RosterChange.objects.count(),2)
