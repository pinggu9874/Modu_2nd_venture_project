import hashlib,json,uuid
from concurrent.futures import ThreadPoolExecutor
from django.test import TestCase,TransactionTestCase,Client
from django.db import connection,close_old_connections
from django.utils import timezone
from rest_framework.test import APIClient
from .test_device_auth import Setup
from .models import Observation,DeviceCredential,ReconciliationReceipt
from gatherings.models import EventState,Membership

class Helpers(Setup):
    def query(self,body=None,query_id=None):
        body=body or self.envelope();raw=json.dumps(body,separators=(',',':'))
        digest=hashlib.sha256(f'{self.event.pk}\n{self.source.pk}\n{self.source.modality}\n{body["request_id"]}\n{raw}'.encode()).hexdigest()
        return dict(schema_version='1.0',reconciliation_id=str(query_id or uuid.uuid4()),request_id=body['request_id'],modality=self.source.modality,digest=digest,body=raw)
    def lookup(self,q,client=None,url=None):
        return (client or self.owner_client).post(url or self.url.replace('/api/device/','/api/input/').replace('observations/','reconcile/'),q,format='json')

class ReconciliationTests(Helpers,TestCase):
    def test_exact_receipt_after_closure_and_device_revocation(self):
        self.issue();body=self.envelope();first=self.send(body);snapshot=Observation.objects.values().get()
        EventState.objects.create(event=self.event,ended_at=timezone.now());DeviceCredential.objects.update(revoked_at=timezone.now())
        self.source.enabled=False;self.source.save(update_fields=['enabled'])
        r=self.lookup(self.query(body));self.assertEqual(r.status_code,200);self.assertEqual(r.data['status'],'confirmed');self.assertEqual(r.data['receipt_id'],first.data['id'])
        self.assertEqual(Observation.objects.values().get(),snapshot);self.assertNotIn('payload',r.data);self.assertNotIn('body',str(ReconciliationReceipt.objects.get().result));self.assertEqual(r['Cache-Control'],'no-store')
    def test_response_loss_retry_returns_immutable_same_result(self):
        self.issue();body=self.envelope();self.send(body);q=self.query(body);first=self.lookup(q).data
        self.assertEqual(self.lookup(q).data,first);self.assertEqual(ReconciliationReceipt.objects.count(),1)
    def test_unknown_is_snapshot_not_nonreceipt_and_new_lookup_can_confirm(self):
        self.issue();body=self.envelope();q=self.query(body);a=self.lookup(q);self.assertEqual(a.data['status'],'unknown');self.assertIsNone(a.data['receipt_id'])
        self.send(body);self.assertEqual(self.lookup(q).data,a.data);self.assertEqual(self.lookup(self.query(body)).data['status'],'confirmed')
    def test_same_observation_id_changed_body_is_conflict_without_receipt(self):
        self.issue();body=self.envelope();self.send(body);body['payload']['latitude']=2
        r=self.lookup(self.query(body));self.assertEqual(r.data['status'],'conflict');self.assertIsNone(r.data['receipt_id']);self.assertEqual(Observation.objects.count(),1)
    def test_same_query_id_changed_request_rejected(self):
        q=self.query();self.lookup(q);other=self.query(query_id=q['reconciliation_id']);self.assertEqual(self.lookup(other).status_code,409);self.assertEqual(ReconciliationReceipt.objects.count(),1)
    def test_device_anonymous_student_other_teacher_denied(self):
        self.issue();q=self.query();self.assertEqual(self.lookup(q,self.device).status_code,403);self.assertEqual(self.lookup(q,APIClient()).status_code,403)
        Membership.objects.create(event=self.event,user=self.other,role='student',display_name='fixture')
        c=APIClient();c.force_authenticate(self.other);self.assertEqual(self.lookup(q,c).status_code,404)
        self.other.is_staff=True;self.other.save();self.assertEqual(self.lookup(q,c).status_code,404);self.assertEqual(ReconciliationReceipt.objects.count(),0)
    def test_ownership_rechecked_before_cached_response(self):
        q=self.query();self.lookup(q);self.event.owner=self.other;self.event.save();self.assertEqual(self.lookup(q).status_code,404)
    def test_scope_request_digest_and_extra_fields_fail_closed(self):
        q=self.query()
        for key,value in [('digest','0'*64),('modality','video'),('request_id',str(uuid.uuid4())),('extra',True)]:
            self.assertEqual(self.lookup(dict(q,**{key:value})).status_code,400)
        self.assertEqual(ReconciliationReceipt.objects.count(),0)
    def test_duplicate_inner_json_keys_rejected(self):
        q=self.query();q['body']=q['body'][:-1]+',"status":"missing"}';q['digest']=hashlib.sha256(f'{self.event.pk}\n{self.source.pk}\nlocation\n{q["request_id"]}\n{q["body"]}'.encode()).hexdigest()
        self.assertEqual(self.lookup(q).status_code,400)
    def test_real_session_csrf_actor_binding_and_short_expiry(self):
        self.owner.set_password('fixture-only-password');self.owner.save();c=Client(enforce_csrf_checks=True)
        s=c.get('/api/input/session/').json();r=c.post('/api/input/reconciliation/session/login/',json.dumps({'username':self.owner.username,'password':'fixture-only-password'}),content_type='application/json',HTTP_X_CSRFTOKEN=s['csrf_token']);self.assertEqual(r.status_code,200)
        self.assertEqual(c.session.get_expiry_age(),300)
        url=self.url.replace('/api/device/','/api/input/').replace('observations/','reconcile/');q=self.query()
        self.assertEqual(c.post(url,json.dumps(q),content_type='application/json').status_code,403)
        headers=dict(HTTP_X_CSRFTOKEN=r.json()['csrf_token'],HTTP_X_WORKFLOW_ACTOR=str(self.other.pk))
        self.assertEqual(c.post(url,json.dumps(q),content_type='application/json',**headers).status_code,403)
        headers['HTTP_X_WORKFLOW_ACTOR']=str(self.owner.pk);self.assertEqual(c.post(url,json.dumps(q),content_type='application/json',**headers).status_code,200)

class ReconciliationRaceTests(Helpers,TransactionTestCase):
    def test_concurrent_same_query_commits_one_audit(self):
        if connection.vendor!='postgresql':self.skipTest('PostgreSQL event serialization')
        self.issue();body=self.envelope();self.send(body);q=self.query(body)
        def work():
            close_old_connections()
            try:
                c=APIClient();c.force_authenticate(self.owner);r=self.lookup(q,c);return r.status_code,r.data
            finally:close_old_connections()
        with ThreadPoolExecutor(2) as pool:results=list(pool.map(lambda _:work(),range(2)))
        self.assertEqual(results[0],results[1]);self.assertEqual(results[0][0],200);self.assertEqual(ReconciliationReceipt.objects.count(),1)
