import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import timedelta
from django.contrib.auth import get_user_model
from django.db import close_old_connections, connection
from django.db.models.deletion import ProtectedError
from django.test import TestCase, TransactionTestCase, Client
from django.utils import timezone
from rest_framework.exceptions import ValidationError
from rest_framework.test import APIClient
from observations.models import Event, Source, Observation
from observations.services import Conflict
from .models import RiskResult, TeacherReview
from .services import save_result, add_review, result_json


class Setup:
    def setUp(self):
        self.owner = get_user_model().objects.create_user(username='risk-owner')
        self.other = get_user_model().objects.create_user(username='other-risk')
        self.event = Event.objects.create(owner=self.owner, name='Fictional event')
        self.source = Source.objects.create(event=self.event, kind='development', modality='location', device_label='fictional input')
        self.observation = self.observe()
        self.client = APIClient()
        self.client.force_authenticate(self.owner)
        self.base = f'/api/risk/events/{self.event.id}/results/'

    def observe(self, source=None, age=0):
        return Observation.objects.create(source=source or self.source, producer=self.owner, request_id=uuid.uuid4(),
            fingerprint='fixture', status='observed', observed_at=timezone.now()-timedelta(seconds=age),
            received_at=timezone.now(), payload={'latitude':0,'longitude':0,'accuracy_m':10})

    def envelope(self, **kw):
        return dict({'schema_version':'1.0','request_id':str(uuid.uuid4()),'adapter_version':'fixture-v1',
            'state':'candidate','title':'시험용 후보','explanation':'절차 확인용 결과',
            'uncertainties':['limited_context'],'evidence_ids':[str(self.observation.id)]}, **kw)

    def result(self, **kw):
        return save_result(self.event.id,self.owner,self.envelope(**kw))[0]

    def review(self, result, **kw):
        return add_review(self.event.id,result.id,self.owner,dict({'request_id':str(uuid.uuid4()),
            'expected_revision':0,'state':'reviewing','note':'시험용 확인 시작'},**kw))


class ResultTests(Setup, TestCase):
    def test_contract_preserves_unknown_and_labels_fixture(self):
        data=result_json(self.result(),True)
        self.assertFalse(data['model_connected']);self.assertEqual(data['risk_state'],'unknown')
        self.assertIn('fixture_only',data['uncertainties']);self.assertIn('model_not_connected',data['uncertainties'])
        self.assertEqual(data['review_state'],'pending');self.assertEqual(data['revision'],0)

    def test_invalid_contract_is_atomic(self):
        for kw in [{'state':'safe'},{'evidence_ids':[]},{'origin':'real'},{'confidence':.9},
                   {'evidence_ids':[str(self.observation.id)]*2},{'uncertainties':['unsupported']},
                   {'title':'x'*121},{'adapter_version':'actual-model'}]:
            with self.assertRaises(ValidationError):self.result(**kw)
        self.assertEqual(RiskResult.objects.count(),0)

    def test_cross_event_evidence_rejected(self):
        event=Event.objects.create(owner=self.owner,name='another')
        source=Source.objects.create(event=event,device_label='x',kind='development',modality='location')
        foreign=self.observe(source)
        with self.assertRaises(ValidationError):self.result(evidence_ids=[str(foreign.id)])

    def test_real_device_cannot_be_used_in_fixture(self):
        self.source.kind='smartphone';self.source.save()
        with self.assertRaises(ValidationError):self.result()

    def test_missing_evidence_and_bound_rejected(self):
        with self.assertRaises(ValidationError):self.result(evidence_ids=[str(uuid.uuid4())])
        with self.assertRaises(ValidationError):self.result(evidence_ids=[str(uuid.uuid4()) for _ in range(21)])

    def test_duplicate_request_and_payload_conflict(self):
        data=self.envelope();a,created=save_result(self.event.id,self.owner,data)
        b,created_again=save_result(self.event.id,self.owner,data)
        self.assertTrue(created);self.assertFalse(created_again);self.assertEqual(a.id,b.id)
        data['title']='changed'
        with self.assertRaises(Conflict):save_result(self.event.id,self.owner,data)

    def test_evidence_snapshot_no_raw_payload_and_later_status(self):
        row=self.result();before=result_json(row,True)['evidence'][0]
        self.assertEqual(before['at_result']['assessment']['input_state'],'available')
        self.source.enabled=False;self.source.save();self.observe()
        after=result_json(row,True)['evidence'][0]
        self.assertEqual(before['at_result'],after['at_result'])
        self.assertIn('source_disabled',after['current']['reasons']);self.assertTrue(after['superseded'])
        self.assertNotIn('payload',after);self.assertNotIn('latitude',str(after))

    def test_stale_snapshot_cannot_be_ready(self):
        self.observation.observed_at=timezone.now()-timedelta(minutes=10);self.observation.save()
        self.assertIn('stale',result_json(self.result(),True)['evidence'][0]['current']['reasons'])

    def test_media_uncertainty_is_exposed(self):
        self.source.modality='video';self.source.save()
        self.assertIn('media_not_verified',result_json(self.result(),True)['evidence'][0]['current']['reasons'])

    def test_non_candidate_states_and_disconnected_validation(self):
        for state in ['insufficient','failed','not_connected']:
            self.assertEqual(self.result(state=state,evidence_ids=[],uncertainties=['model_not_connected']).state,state)
        with self.assertRaises(ValidationError):self.result(adapter_version='disconnected-v1')
        self.assertEqual(self.result(adapter_version='disconnected-v1',state='not_connected',evidence_ids=[]).origin,'disconnected')

    def test_result_api_is_read_only_and_owner_scoped(self):
        result=self.result();url=self.base+str(result.id)+'/'
        self.assertEqual(self.client.get(url).status_code,200)
        for method in ['post','patch','delete']:self.assertEqual(getattr(self.client,method)(url,{},format='json').status_code,405)
        self.assertEqual(self.client.post(self.base,{},format='json').status_code,405)
        self.client.force_authenticate(self.other)
        self.assertEqual(self.client.get(url).status_code,404);self.assertEqual(self.client.get(self.base).status_code,404)
        self.client.force_authenticate(None);self.assertEqual(self.client.get(self.base).status_code,403)

    def test_pagination_and_no_store(self):
        for _ in range(3):self.result()
        response=self.client.get(self.base+'?limit=2')
        self.assertEqual(len(response.json()['results']),2);self.assertEqual(response.json()['next_offset'],2)
        self.assertIn('no-store',response['Cache-Control'])
        self.assertEqual(len(self.client.get(self.base+'?limit=2&offset=2').json()['results']),1)
        for query in ['limit=0','limit=51','offset=-1','offset=10001','limit=no']:self.assertEqual(self.client.get(self.base+'?'+query).status_code,400)

    def test_evidence_deletion_protected(self):
        self.result()
        with self.assertRaises(ProtectedError):self.observation.delete()


class ReviewTests(Setup, TestCase):
    def test_review_state_sequence_and_history(self):
        row=self.result();self.review(row)
        self.review(row,expected_revision=1,state='action_recorded',note='현장 확인 내용을 기록')
        self.review(row,expected_revision=2,state='reviewing',note='추가 확인 사유')
        self.review(row,expected_revision=3,state='dismissed',note='후보 제외 사유')
        data=result_json(row,True)
        self.assertEqual(data['revision'],4);self.assertEqual(data['state'],'candidate')
        self.assertEqual(data['risk_state'],'unknown');self.assertEqual(data['review_state'],'dismissed')
        self.assertEqual([x['revision'] for x in data['reviews']],[1,2,3,4])

    def test_close_requires_review_and_closed_requires_reopen(self):
        row=self.result()
        with self.assertRaises(Conflict):self.review(row,state='dismissed')
        self.review(row);self.review(row,expected_revision=1,state='dismissed')
        with self.assertRaises(Conflict):self.review(row,expected_revision=2,state='action_recorded')

    def test_revision_conflict_does_not_overwrite(self):
        row=self.result();self.review(row)
        with self.assertRaises(Conflict):self.review(row,note='stale draft')
        self.assertEqual(row.reviews.count(),1)

    def test_retry_returns_original_even_after_newer_review(self):
        row=self.result();request=str(uuid.uuid4())
        a,_=self.review(row,request_id=request);self.review(row,expected_revision=1)
        b,created=self.review(row,request_id=request)
        self.assertEqual(a.id,b.id);self.assertFalse(created);self.assertEqual(row.reviews.count(),2)
        with self.assertRaises(Conflict):self.review(row,request_id=request,note='changed')

    def test_empty_long_unknown_fields_rejected(self):
        row=self.result()
        for kw in [{'note':''},{'note':'   '},{'note':'x'*2001},{'expected_revision':-1},{'state':'safe'},{'actor_id':2}]:
            with self.assertRaises(ValidationError):self.review(row,**kw)
        self.assertFalse(row.reviews.exists())

    def test_api_cross_owner_and_event_denied(self):
        row=self.result();url=self.base+str(row.id)+'/reviews/'
        self.client.force_authenticate(self.other)
        self.assertEqual(self.client.post(url,{},format='json').status_code,404)
        self.client.force_authenticate(self.owner)
        other=Event.objects.create(owner=self.owner,name='other')
        data={'request_id':str(uuid.uuid4()),'expected_revision':0,'state':'reviewing','note':'x'}
        self.assertEqual(self.client.post(f'/api/risk/events/{other.id}/results/{row.id}/reviews/',data,format='json').status_code,404)
        self.assertEqual(self.client.post(url,data,format='json').status_code,201)
        self.assertEqual(self.client.post(url,data,format='json').status_code,200)

    def test_csrf_required(self):
        row=self.result();client=Client(enforce_csrf_checks=True);client.force_login(self.owner)
        self.assertEqual(client.post(self.base+str(row.id)+'/reviews/',data='{}',content_type='application/json').status_code,403)

    def test_review_history_capped(self):
        row=self.result()
        TeacherReview.objects.create(result=row,actor=self.owner,request_id=uuid.uuid4(),revision=100,state='reviewing',note='cap',fingerprint='x')
        with self.assertRaises(Conflict):self.review(row,expected_revision=100)


class ConcurrencyTests(Setup, TransactionTestCase):
    def test_competing_reviews_only_one_wins(self):
        row=self.result()
        def run(_):
            close_old_connections()
            try:
                self.review(row);return 'saved'
            except Conflict:return 'conflict'
            finally:connection.close()
        with ThreadPoolExecutor(max_workers=2) as pool:out=list(pool.map(run,range(2)))
        self.assertCountEqual(out,['saved','conflict']);self.assertEqual(row.reviews.count(),1)

    def test_parallel_identical_results_only_one(self):
        data=self.envelope()
        def run(_):
            close_old_connections()
            try:return save_result(self.event.id,self.owner,data)[1]
            finally:connection.close()
        with ThreadPoolExecutor(max_workers=2) as pool:out=list(pool.map(run,range(2)))
        self.assertCountEqual(out,[True,False]);self.assertEqual(RiskResult.objects.count(),1)
