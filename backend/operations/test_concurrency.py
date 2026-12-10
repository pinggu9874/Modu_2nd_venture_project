import copy
import json
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from unittest import skipUnless
from django.contrib.auth import get_user_model
from django.db import connection, connections
from django.test import TestCase, TransactionTestCase
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event, Source
from gatherings.models import Membership, EventState
from .models import SafetyCase, SafetyAction, ParticipantSourceLink, OperationReceipt


@skipUnless(connection.vendor=='postgresql','Real PostgreSQL connections required')
class OperationsConcurrencyTests(TransactionTestCase):
    def setUp(self):
        U=get_user_model();self.owner=U.objects.create_user('ops-pg-owner');self.student=U.objects.create_user('ops-pg-student')
        self.event=Event.objects.create(owner=self.owner,name='Synthetic operations race')
        Membership.objects.create(event=self.event,user=self.student,role='student',display_name='A')

    def post(self,event,body,user):
        c=APIClient();c.raise_request_exception=False;c.force_authenticate(get_user_model().objects.get(pk=user))
        r=c.post(f'/api/operations/events/{event}/commands/',copy.deepcopy(body),format='json')
        return r.status_code,r.data

    def race(self,jobs):
        barrier=threading.Barrier(len(jobs))
        def run(job):
            connections.close_all()
            try:barrier.wait(10);return self.post(*job)
            finally:connections.close_all()
        with ThreadPoolExecutor(len(jobs)) as pool:return list(pool.map(run,jobs))

    def test_simultaneous_same_sos_uuid_one_case_and_one_receipt(self):
        body={'action':'open_sos','request_id':str(uuid.uuid4()),'message':'Synthetic repeat'}
        rows=self.race([(self.event.pk,body,self.student.pk)]*2)
        self.assertEqual([x[0] for x in rows],[200,200],rows)
        self.assertEqual(sum(x[1]['replayed'] for x in rows),1)
        self.assertEqual((SafetyCase.objects.count(),SafetyAction.objects.count(),OperationReceipt.objects.count()),(1,1,1))
        self.assertEqual(EventState.objects.get(event=self.event).revision,1)

    def test_cross_event_same_actor_uuid_conflict_rolls_back_losing_case(self):
        other=Event.objects.create(owner=self.owner,name='Other race')
        Membership.objects.create(event=other,user=self.student,role='student',display_name='A')
        body={'action':'open_sos','request_id':str(uuid.uuid4())}
        rows=self.race([(event.pk,body,self.student.pk) for event in (self.event,other)])
        self.assertEqual(sorted(x[0] for x in rows),[200,409],rows)
        self.assertEqual((SafetyCase.objects.count(),SafetyAction.objects.count(),OperationReceipt.objects.count()),(1,1,1))
        self.assertEqual(EventState.objects.count(),1)

    def test_distinct_teacher_acknowledgements_one_revision_winner(self):
        status,created=self.post(self.event.pk,{'action':'open_sos','request_id':str(uuid.uuid4())},self.student.pk)
        self.assertEqual(status,200)
        jobs=[(self.event.pk,{'action':'acknowledge','request_id':str(uuid.uuid4()),'case_id':created['case_id'],'expected_revision':1},self.owner.pk) for _ in range(2)]
        rows=self.race(jobs);self.assertEqual(sorted(x[0] for x in rows),[200,409],rows)
        self.assertEqual(SafetyCase.objects.get().revision,2)
        self.assertEqual(SafetyAction.objects.filter(action='acknowledge').count(),1)


class SnapshotLimitTests(TestCase):
    def test_postgres_unstorable_text_rejected_before_any_sos_write(self):
        U=get_user_model();owner=U.objects.create_user('unicode-owner');student=U.objects.create_user('unicode-student')
        event=Event.objects.create(owner=owner,name='Synthetic input encoding')
        Membership.objects.create(event=event,user=student,role='student',display_name='A')
        c=APIClient();c.force_authenticate(student)
        for text in ('\x00','\ud800','\udfff','message\x00suffix'):
            with self.subTest(text=repr(text)):
                body=json.dumps({'action':'open_sos','request_id':str(uuid.uuid4()),'message':text},ensure_ascii=True)
                r=c.post(f'/api/operations/events/{event.pk}/commands/',body,content_type='application/json')
                self.assertEqual(r.status_code,400,r.data);self.assertEqual(str(r.data['code']),'invalid_text')
        self.assertEqual(SafetyCase.objects.count(),0);self.assertEqual(OperationReceipt.objects.count(),0)

    def test_oversized_legacy_roster_and_sources_are_explicitly_partial(self):
        U=get_user_model();owner=U.objects.create_user('limit-owner');student=U.objects.create_user('limit-student')
        event=Event.objects.create(owner=owner,name='Synthetic historical provisioning')
        member=Membership.objects.create(event=event,user=student,role='student',display_name='A')
        extra=[U(username=f'limit-{i}') for i in range(100)];U.objects.bulk_create(extra)
        Membership.objects.bulk_create([Membership(event=event,user=u,role='student',display_name=u.username) for u in extra])
        sources=Source.objects.bulk_create([Source(event=event,kind='development',modality='video',device_label=f'Stream {i}') for i in range(101)])
        ParticipantSourceLink.objects.bulk_create([ParticipantSourceLink(source=s,member=member,created_by=owner,verified_at=timezone.now(),reason='Synthetic legacy import') for s in sources])
        c=APIClient();c.force_authenticate(owner);r=c.get(f'/api/operations/events/{event.pk}/snapshot/')
        self.assertEqual(r.status_code,200,r.data)
        for key in ('members','sources','links'):
            self.assertEqual(len(r.data[key]),100);self.assertEqual(r.data[key+'_total'],101)
            self.assertTrue(r.data[key+'_truncated']);self.assertTrue(r.data[key+'_has_more'])
        c.force_authenticate(student);r=c.get(f'/api/operations/events/{event.pk}/snapshot/')
        self.assertEqual(r.data['members_total'],0);self.assertEqual(r.data['sources_total'],0)
        self.assertEqual(r.data['links_total'],101)
