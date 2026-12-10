import hashlib
import json
import uuid
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import patch
from django.contrib.auth import get_user_model
from django.db import IntegrityError, close_old_connections, connection
from django.test import TestCase, TransactionTestCase, Client
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event
from observations.services import Conflict
from gatherings.models import EventState, Membership
from .models import RiskResult, TeacherReview, ReviewReceipt
from .services import add_review, recover_review, fingerprint, validate_review


class Setup:
    def setUp(self):
        U = get_user_model()
        self.owner = U.objects.create_user('v043-review-owner')
        self.other = U.objects.create_user('v043-review-other')
        self.event = Event.objects.create(owner=self.owner, name='Synthetic review preservation')
        self.result = RiskResult.objects.create(event=self.event, request_id=uuid.uuid4(),
            fingerprint='synthetic', origin='fixture', adapter_version='fixture-v1', state='candidate',
            title='Synthetic only', explanation='No model or actual safety verdict', uncertainties=['fixture_only'])
        self.url = f'/api/risk/events/{self.event.pk}/results/{self.result.pk}/reviews/'
        self.client = APIClient()
        self.client.force_authenticate(self.owner)
        self.body = {'request_id': str(uuid.uuid4()), 'expected_revision': 0,
                     'state': 'reviewing', 'note': '합성 교사 메모 🧭'}

    def post(self, body=None):
        return self.client.post(self.url, body or self.body, format='json', HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))

    def recover(self, body=None):
        return self.client.post(self.url+'recovery/', {'kind':'risk_review','command':body or self.body},
                                format='json', HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))

    def snapshot(self):
        return json.dumps(list(TeacherReview.objects.order_by('pk').values()), sort_keys=True, default=str)


class PreservationTests(Setup, TestCase):
    def test_create_and_replay_return_exact_receipt_and_stable_commit(self):
        a=self.post();b=self.post()
        self.assertEqual((a.status_code,b.status_code),(201,200))
        x,y=a.json(),b.json();self.assertTrue(x['created']);self.assertFalse(y['created'])
        self.assertEqual(x['confirmation'],y['confirmation']);self.assertEqual(x['committed_at'],y['committed_at'])
        proof=x['confirmation']
        self.assertEqual(proof['version'],'risk-review-confirmation-v043')
        self.assertEqual(proof['kind'],'risk_review');self.assertEqual(proof['actor_id'],self.owner.pk)
        self.assertEqual(proof['event_id'],str(self.event.pk));self.assertEqual(proof['result_id'],str(self.result.pk))
        self.assertEqual(proof['request_id'],self.body['request_id']);self.assertEqual(proof['revision'],1)
        canonical=json.dumps(self.body,ensure_ascii=True,sort_keys=True,separators=(',',':'))
        self.assertEqual(proof['command_digest'],hashlib.sha256(canonical.encode()).hexdigest())
        self.assertEqual((TeacherReview.objects.count(),ReviewReceipt.objects.count()),(1,1))

    def test_exact_recovery_after_lost_response_is_readonly(self):
        self.post();before=self.snapshot();receipt=list(ReviewReceipt.objects.values())
        a=self.recover();b=self.recover()
        self.assertEqual(a.status_code,200);self.assertEqual(a.json()['state'],'committed')
        self.assertEqual(a.json()['confirmation'],b.json()['confirmation'])
        self.assertEqual(before,self.snapshot());self.assertEqual(receipt,list(ReviewReceipt.objects.values()))
        self.assertIn('no-store',a['Cache-Control'])

    def test_unknown_is_not_a_committed_proof_and_creates_no_rows(self):
        r=self.recover();self.assertEqual(r.status_code,200);data=r.json()
        self.assertEqual(data['state'],'not_recorded');self.assertIsNone(data['confirmation'])
        self.assertEqual(data['ordering'],'same_revision_unknown');self.assertEqual(data['current_revision'],0)
        self.assertEqual(data['query_confirmation']['version'],'risk-review-query-v043')
        self.assertEqual(data['query_confirmation']['request_id'],self.body['request_id'])
        self.assertEqual((TeacherReview.objects.count(),ReviewReceipt.objects.count()),(0,0))

    def test_not_recorded_revision_ordering_does_not_rewrite_command(self):
        ahead={**self.body,'expected_revision':2};self.assertEqual(self.recover(ahead).json()['ordering'],'revision_ahead')
        self.post();pending={**self.body,'request_id':str(uuid.uuid4())}
        self.assertEqual(self.recover(pending).json()['ordering'],'past_revision')
        self.assertEqual(self.recover(pending).json()['request_id'],pending['request_id'])
        self.assertEqual(ReviewReceipt.objects.count(),1)

    def test_original_exact_receipt_survives_newer_review_and_cap(self):
        first=self.post().json();self.post({**self.body,'request_id':str(uuid.uuid4()),'expected_revision':1,'note':'Second'})
        TeacherReview.objects.create(result=self.result,actor=self.owner,request_id=uuid.uuid4(),
            fingerprint='cap',revision=100,state='reviewing',note='Synthetic cap')
        self.assertEqual(self.recover().json()['confirmation'],first['confirmation'])
        self.assertEqual(self.post().status_code,200)

    def test_same_uuid_changed_raw_whitespace_rejected_even_if_normalized_same(self):
        body={**self.body,'note':'  same note  '};self.post(body);before=self.snapshot()
        changed={**body,'note':'same note'}
        self.assertEqual(self.post(changed).status_code,409)
        self.assertEqual(self.recover(changed).status_code,409)
        self.assertEqual(before,self.snapshot());self.assertEqual(ReviewReceipt.objects.count(),1)

    def test_same_uuid_changed_spelling_rejected_and_key_order_irrelevant(self):
        self.post();body=dict(reversed(list(self.body.items())))
        self.assertEqual(self.post(body).status_code,200)
        changed={**self.body,'request_id':self.body['request_id'].upper()}
        self.assertEqual(self.post(changed).status_code,409)
        self.assertEqual(TeacherReview.objects.count(),1)

    def test_legacy_row_remains_immutable_without_fabricated_receipt(self):
        values=validate_review(self.body)
        TeacherReview.objects.create(result=self.result,actor=self.owner,request_id=values['request_id'],
            fingerprint=fingerprint(values),revision=1,state=values['state'],note=values['note'])
        before=self.snapshot()
        for r in [self.recover(),self.post()]:
            self.assertEqual(r.status_code,200);self.assertEqual(r.json()['state'],'legacy_unverifiable')
            self.assertIsNone(r.json()['confirmation']);self.assertIsNone(r.json()['committed_at'])
        self.assertEqual(before,self.snapshot());self.assertFalse(ReviewReceipt.objects.exists())

    def test_legacy_changed_normalized_body_conflict_does_not_mutate(self):
        values=validate_review(self.body)
        TeacherReview.objects.create(result=self.result,actor=self.owner,request_id=values['request_id'],
            fingerprint=fingerprint(values),revision=1,state=values['state'],note=values['note'])
        before=self.snapshot()
        self.assertEqual(self.recover({**self.body,'note':'another'}).status_code,409)
        self.assertEqual(before,self.snapshot());self.assertFalse(ReviewReceipt.objects.exists())

    def test_current_owner_and_current_actor_required_before_replay(self):
        self.post();before=self.snapshot()
        self.client.force_authenticate(self.other)
        for path in [self.url,self.url+'recovery/']:
            body=self.body if path==self.url else {'kind':'risk_review','command':self.body}
            self.assertEqual(self.client.post(path,body,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.other.pk)).status_code,404)
        Membership.objects.create(event=self.event,user=self.other,role='teacher',display_name='Co teacher')
        self.assertEqual(self.client.post(self.url+'recovery/',{'kind':'risk_review','command':self.body},format='json',
            HTTP_X_WORKFLOW_ACTOR=str(self.other.pk)).status_code,404)
        self.client.force_authenticate(self.owner)
        self.assertEqual(self.client.post(self.url,self.body,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.other.pk)).status_code,403)
        self.assertEqual(before,self.snapshot())

    def test_owner_transfer_preserves_history_and_rejects_false_actor_receipt(self):
        self.post();before=self.snapshot();self.event.owner=self.other;self.event.save(update_fields=['owner'])
        self.assertEqual(self.recover().status_code,404)
        self.client.force_authenticate(self.other)
        r=self.client.post(self.url+'recovery/',{'kind':'risk_review','command':self.body},format='json',
            HTTP_X_WORKFLOW_ACTOR=str(self.other.pk))
        self.assertEqual(r.status_code,409);self.assertEqual(before,self.snapshot())

    def test_deactivated_actor_is_denied_even_with_stale_authenticated_object(self):
        self.post();before=self.snapshot();get_user_model().objects.filter(pk=self.owner.pk).update(is_active=False)
        self.assertEqual(self.recover().status_code,404);self.assertEqual(self.post().status_code,404)
        self.assertEqual(before,self.snapshot())

    def test_wrong_event_or_result_cannot_supply_proof(self):
        self.post();other_event=Event.objects.create(owner=self.owner,name='Other')
        paths=[f'/api/risk/events/{other_event.pk}/results/{self.result.pk}/reviews/recovery/',
               f'/api/risk/events/{self.event.pk}/results/{uuid.uuid4()}/reviews/recovery/']
        for path in paths:self.assertEqual(self.client.post(path,{'kind':'risk_review','command':self.body},format='json',
            HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk)).status_code,404)
        self.assertEqual(ReviewReceipt.objects.count(),1)

    def test_invalid_recovery_shape_and_unsupported_method(self):
        for body in [{},self.body,{'kind':'operations','command':self.body},
                     {'kind':'risk_review','command':self.body,'extra':1}, {'kind':'risk_review','command':[]}]:
            self.assertEqual(self.client.post(self.url+'recovery/',body,format='json',
                HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk)).status_code,400)
        for method in ['get','put','patch','delete']:
            self.assertEqual(getattr(self.client,method)(self.url+'recovery/').status_code,405)

    def test_invalid_command_types_and_text_are_atomic(self):
        bad=[{'note':''},{'note':' '*3},{'note':'x'*2001},{'note':'nul\x00'}, {'note':'\ud800'},
             {'expected_revision':True},{'expected_revision':'0'},{'expected_revision':-1},
             {'expected_revision':101},{'state':[]},{'request_id':1},{'unknown':1}]
        for values in bad:
            raw=json.dumps({**self.body,**values},ensure_ascii=True)
            self.assertEqual(self.client.post(self.url,raw,content_type='application/json',
                HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk)).status_code,400)
            recovery=json.dumps({'kind':'risk_review','command':{**self.body,**values}},ensure_ascii=True)
            self.assertEqual(self.client.post(self.url+'recovery/',recovery,content_type='application/json',
                HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk)).status_code,400)
        self.assertFalse(TeacherReview.objects.exists());self.assertFalse(ReviewReceipt.objects.exists())

    def test_recovery_requires_actor_bound_header_even_with_owner_session(self):
        self.post();before=self.snapshot()
        r=self.client.post(self.url+'recovery/',{'kind':'risk_review','command':self.body},format='json')
        self.assertEqual(r.status_code,403)
        self.assertEqual(r.json()['code'],'workflow_actor_required')
        self.assertEqual(before,self.snapshot());self.assertEqual(ReviewReceipt.objects.count(),1)

    def test_ambiguous_and_oversized_json_never_creates_receipt(self):
        duplicate=json.dumps(self.body)[:-1]+',"note":"different"}'
        for raw in [duplicate,'['*100+'0'+']'*100,' '*32769]:
            r=self.client.post(self.url,raw,content_type='application/json')
            self.assertEqual(r.status_code,400)
        self.assertFalse(ReviewReceipt.objects.exists())

    def test_receipt_failure_rolls_back_human_record(self):
        with patch('risk_reviews.services.ReviewReceipt.objects.create',side_effect=IntegrityError('injected receipt failure')):
            with self.assertRaises(IntegrityError):add_review(self.event.pk,self.result.pk,self.owner,self.body)
        self.assertFalse(TeacherReview.objects.exists());self.assertFalse(ReviewReceipt.objects.exists())

    def test_event_end_does_not_remove_exact_proof_or_change_closure(self):
        self.post();snapshot={'synthetic':'immutable closure'}
        state=EventState.objects.create(event=self.event,ended_at=timezone.now(),closure_snapshot=snapshot)
        self.assertEqual(self.recover().json()['state'],'committed')
        new={**self.body,'request_id':str(uuid.uuid4()),'expected_revision':1,'note':'Post-event human review'}
        self.assertEqual(self.post(new).status_code,201);state.refresh_from_db()
        self.assertEqual(state.closure_snapshot,snapshot)

    def test_csrf_required_for_recovery(self):
        client=Client(enforce_csrf_checks=True);client.force_login(self.owner)
        r=client.post(self.url+'recovery/',json.dumps({'kind':'risk_review','command':self.body}),content_type='application/json')
        self.assertEqual(r.status_code,403)

    def test_bearer_alone_does_not_authenticate_risk_workflow(self):
        client=APIClient()
        r=client.post(self.url+'recovery/',{'kind':'risk_review','command':self.body},format='json',HTTP_AUTHORIZATION='Bearer synthetic-invalid')
        self.assertEqual(r.status_code,403)


class ConcurrentReceiptTests(Setup, TransactionTestCase):
    def test_parallel_identical_review_has_one_record_and_receipt(self):
        def run(_):
            close_old_connections()
            try:return add_review(self.event.pk,self.result.pk,self.owner,self.body)[1]
            finally:connection.close()
        with ThreadPoolExecutor(max_workers=3) as pool:out=list(pool.map(run,range(3)))
        self.assertEqual(out.count(True),1);self.assertEqual(out.count(False),2)
        self.assertEqual((TeacherReview.objects.count(),ReviewReceipt.objects.count()),(1,1))

    def test_competing_revisions_have_one_exact_commit(self):
        def run(_):
            close_old_connections()
            try:
                add_review(self.event.pk,self.result.pk,self.owner,{**self.body,'request_id':str(uuid.uuid4())});return 'saved'
            except Conflict:return 'conflict'
            finally:connection.close()
        with ThreadPoolExecutor(max_workers=2) as pool:out=list(pool.map(run,range(2)))
        self.assertCountEqual(out,['saved','conflict'])
        self.assertEqual((TeacherReview.objects.count(),ReviewReceipt.objects.count()),(1,1))
