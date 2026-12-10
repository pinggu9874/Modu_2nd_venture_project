import uuid
from concurrent.futures import ThreadPoolExecutor
from threading import Event as Signal
from django.test import TestCase, TransactionTestCase
from django.db import connection, close_old_connections, transaction
from django.db.models import F
from django.utils import timezone
from rest_framework.test import APIClient
from .test_device_auth import Setup
from .models import Event, Observation
from gatherings.models import EventState, Round
from gatherings.services import command

def ready(case):
    EventState.objects.create(event=case.event,activity_started_at=timezone.now())
    Round.objects.create(event=case.event,number=1,status='completed',created_by=case.owner,place='fixture',instruction='fixture',completion_snapshot={})

class ClosureInputTests(Setup,TestCase):
    def close(self):
        ready(self)
        return command(self.event.pk,self.owner,dict(action='end_event',request_id=str(uuid.uuid4()),expected_revision=0,verified=True))
    def control(self,url=None):return self.device.post(url or self.url.replace('observations/','control/'),{},format='json')
    def test_new_input_rejected_and_previous_exact_receipt_replayed(self):
        self.issue();body=self.envelope();first=self.send(body);self.assertEqual(first.status_code,201)
        self.close();self.assertEqual(self.send().status_code,410)
        replay=self.send(body);self.assertEqual(replay.status_code,200)
        from datetime import datetime
        self.assertEqual(first.data['id'],replay.data['id'])
        for key in ('observed_at','received_at'):self.assertEqual(datetime.fromisoformat(first.data[key]),datetime.fromisoformat(replay.data[key]))
        self.assertEqual(Observation.objects.count(),1)
    def test_same_id_changed_body_still_conflicts_after_close(self):
        self.issue();body=self.envelope();self.send(body);self.close();body['payload']['latitude']=1
        self.assertEqual(self.send(body).status_code,409)
    def test_teacher_ingest_also_closed(self):
        self.close();url=self.url.replace('/api/device/','/api/input/')
        self.assertEqual(self.owner_client.post(url,self.envelope(),format='json').status_code,410)
    def test_control_minimal_and_scope_bound(self):
        self.issue();a=self.control();self.assertEqual(a.status_code,200);self.assertEqual(a.data['state'],'open')
        self.assertEqual(set(a.data),{'event_id','source_id','state','policy_version','ended_at'})
        self.close();self.assertEqual(self.control().data['state'],'closed')
        self.assertEqual(self.control(self.url.replace('observations/','control/').replace(str(self.source.pk),str(uuid.uuid4()))).status_code,403)
        self.assertEqual(self.control(self.url.replace('observations/','control/').replace(str(self.event.pk),str(uuid.uuid4()))).status_code,404)
    def test_control_requires_valid_credential_and_empty_body(self):
        self.assertEqual(self.control().status_code,401);self.issue()
        self.assertEqual(self.device.post(self.url.replace('observations/','control/'),{'extra':1},format='json').status_code,400)
        from .models import DeviceCredential
        DeviceCredential.objects.update(revoked_at=timezone.now())
        self.assertEqual(self.control().status_code,401)
    def test_device_never_gets_teacher_read_permission(self):
        self.issue();self.assertEqual(self.device.get(self.url.replace('observations/','control/')).status_code,405)
        self.assertIn(self.device.get(f'/api/gather/events/{self.event.pk}/').status_code,(401,403))

class ClosureRaceTests(Setup,TransactionTestCase):
    def test_close_wins_waiting_ingest(self):
        if connection.vendor!='postgresql':self.skipTest('PostgreSQL lock ordering')
        self.issue();ready(self)
        started=Signal()
        def send():
            close_old_connections()
            try:
                c=APIClient();c.credentials(HTTP_AUTHORIZATION='Device '+self.token);started.set()
                return c.post(self.url,self.envelope(),format='json').status_code
            finally:close_old_connections()
        with ThreadPoolExecutor(1) as pool:
            with transaction.atomic():
                Event.objects.filter(pk=self.event.pk).update(name=F('name'))
                future=pool.submit(send);self.assertTrue(started.wait(5))
                command(self.event.pk,self.owner,dict(action='end_event',request_id=str(uuid.uuid4()),expected_revision=0,verified=True))
            self.assertEqual(future.result(10),410)
        self.assertEqual(Observation.objects.count(),0)
    def test_ingest_wins_then_close_and_replay(self):
        if connection.vendor!='postgresql':self.skipTest('PostgreSQL lock ordering')
        self.issue();ready(self)
        started=Signal();body=self.envelope()
        def close():
            close_old_connections()
            try:
                started.set();return command(self.event.pk,self.owner,dict(action='end_event',request_id=str(uuid.uuid4()),expected_revision=0,verified=True))
            finally:close_old_connections()
        with ThreadPoolExecutor(1) as pool:
            with transaction.atomic():
                Event.objects.filter(pk=self.event.pk).update(name=F('name'))
                future=pool.submit(close);self.assertTrue(started.wait(5))
                self.assertEqual(self.send(body).status_code,201)
            future.result(10)
        self.assertEqual(self.send(body).status_code,200);self.assertEqual(self.send().status_code,410)
