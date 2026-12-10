"""HTTP confirmation binds actor, route, kind, request and exact parsed body."""
import hashlib
import json
import uuid
from django.contrib.auth import get_user_model
from django.test import TestCase
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event
from enrollment.models import Invitation, EnrollmentReceipt
from .models import Membership, EventState, Round, Target, Receipt


class ConfirmationTests(TestCase):
    def setUp(self):
        users = get_user_model()
        self.teacher = users.objects.create_user('confirmation-teacher')
        self.student = users.objects.create_user('confirmation-student')
        self.joiner = users.objects.create_user('confirmation-joiner')
        self.assistant = users.objects.create_user('confirmation-assistant')
        self.outsider = users.objects.create_user('confirmation-outsider')
        self.event = Event.objects.create(owner=self.teacher, name='Synthetic confirmation event')
        self.member = Membership.objects.create(event=self.event, user=self.student, role='student', display_name='A')
        Membership.objects.create(event=self.event, user=self.assistant, role='teacher', display_name='B')
        self.client = APIClient()
        self.client.force_authenticate(self.teacher)
        self.base = f'/api/gather/events/{self.event.pk}/'
        self.invites = f'/api/enrollment/events/{self.event.pk}/invitations/'

    def revision(self):
        state = EventState.objects.filter(event=self.event).first()
        return state.revision if state else 0

    def body(self, action='create', **extra):
        return {'request_id': str(uuid.uuid4()), 'action': action, 'expected_revision': self.revision(),
                **({'place': '정문 🚸', 'instruction': '여기에 모여요'} if action == 'create' else {}), **extra}

    def issue_body(self):
        return {'request_id': str(uuid.uuid4()), 'username': self.joiner.username,
                'display_name': '가상 학생 🚸', 'ttl_minutes': 15, 'expected_event_revision': self.revision()}

    def post(self, path, body, status=200):
        response = self.client.post(path, body, format='json')
        self.assertEqual(response.status_code, status, response.data)
        self.assertEqual(response['Cache-Control'], 'no-store')
        if status != 200:
            self.assertNotIn('confirmation', response.data)
        return response.data

    def recovery(self, body, kind='gather', event=None, invitation_id=None, status=200):
        payload = {'kind': kind, 'command': body}
        if invitation_id is not None:
            payload['invitation_id'] = invitation_id
        return self.post(f'/api/gather/events/{(event or self.event).pk}/recovery/', payload, status)

    def assert_confirmation(self, response, body, kind='gather', actor=None, event=None, invitation_id=None):
        expected = {
            'version': 'workflow-confirmation-v039', 'actor_id': (actor or self.teacher).pk,
            'event_id': str((event or self.event).pk), 'request_id': str(uuid.UUID(body['request_id'])),
            'kind': kind,
            'command_digest': hashlib.sha256(json.dumps(body, sort_keys=True, separators=(',', ':'), ensure_ascii=True).encode()).hexdigest(),
        }
        if invitation_id is not None:
            expected['invitation_id'] = str(uuid.UUID(invitation_id))
        self.assertEqual(response['confirmation'], expected)
        self.assertNotIn('command', response['confirmation'])
        self.assertNotIn('token', response['confirmation'])

    def db_snapshot(self):
        return {model.__name__: list(model.objects.order_by('pk').values()) for model in
                [EventState, Round, Target, Membership, Receipt, Invitation, EnrollmentReceipt]}

    def test_gather_direct_replay_reordered_lookup_match_without_mutating_receipt(self):
        body = self.body()
        first = self.post(self.base+'actions/', body)
        self.assert_confirmation(first, body)
        reordered = dict(reversed(list(body.items())))
        replay = self.post(self.base+'actions/', reordered)
        self.assertTrue(replay['replayed'])
        self.assertEqual(first['confirmation'], replay['confirmation'])
        before = self.db_snapshot()
        lookup = self.recovery(reordered)
        self.assertEqual(lookup['state'], 'committed')
        self.assertEqual(first['confirmation'], lookup['confirmation'])
        self.assertEqual(before, self.db_snapshot())
        self.assertEqual(Receipt.objects.count(), 1)
        self.assertNotIn('confirmation', Receipt.objects.get().result)

    def test_raw_uuid_case_is_hashed_before_validation_normalizes_it(self):
        body = self.body(request_id='ABCDEFAB-CDEF-4ABC-8DEF-ABCDEFABCDEF')
        first = self.post(self.base+'actions/', body)
        self.assert_confirmation(first, body)
        self.assertEqual(first['request_id'], body['request_id'].lower())
        self.assertEqual(first['confirmation'], self.recovery(body)['confirmation'])
        normalized = {**body, 'request_id': body['request_id'].lower()}
        lookup = self.recovery(normalized)
        self.assertEqual(lookup['state'], 'committed')
        self.assert_confirmation(lookup, normalized)
        self.assertNotEqual(lookup['confirmation']['command_digest'], first['confirmation']['command_digest'])
        self.assertEqual(Receipt.objects.count(), 1)

    def test_unicode_and_control_escape_contract_uses_an_independent_canonical_vector(self):
        body = {'request_id':'12345678-1234-4234-8234-123456789abc', 'action':'create',
                'expected_revision':0, 'place':'가😀\x7f', 'instruction':'줄\n"\\/'}
        canonical = r'{"action":"create","expected_revision":0,"instruction":"\uc904\n\"\\/","place":"\uac00\ud83d\ude00\u007f","request_id":"12345678-1234-4234-8234-123456789abc"}'
        result = self.post(self.base+'actions/', body)
        self.assertEqual(result['confirmation']['command_digest'], hashlib.sha256(canonical.encode('ascii')).hexdigest())
        self.assertEqual(result['confirmation'], self.recovery(body)['confirmation'])

    def test_roster_direct_and_lookup_bind_kind_body_and_route(self):
        created = self.post(self.base+'actions/', self.body())
        target = Target.objects.get(round_id=created['round_id'])
        body = self.body('set_attendance', round_id=created['round_id'], target_id=str(target.pk),
                         reason='교사 확인', verified=True, disposition='late')
        result = self.post(self.base+'roster/actions/', body)
        self.assert_confirmation(result, body, 'roster')
        self.assertEqual(result['confirmation'], self.recovery(body, 'roster')['confirmation'])
        self.recovery(body, 'gather', status=400)

    def test_issue_and_decision_contract_is_top_level_and_lookup_redacts_tokens(self):
        issue = self.issue_body()
        issued = self.post(self.invites, issue)
        self.assert_confirmation(issued, issue, 'enrollment_issue')
        self.assertNotIn('confirmation', issued['receipt'])
        before = self.db_snapshot()
        lookup = self.recovery(issue, 'enrollment_issue')
        self.assertEqual(issued['confirmation'], lookup['confirmation'])
        self.assertNotIn('token', lookup)
        self.assertEqual(before, self.db_snapshot())
        invitation_id = issued['invitation']['id']
        decision = {'request_id':str(uuid.uuid4()), 'action':'revoke', 'expected_revision':1, 'reason':'교사 확인'}
        decided = self.post(self.invites+invitation_id+'/decision/', decision)
        self.assert_confirmation(decided, decision, 'enrollment_decide', invitation_id=invitation_id)
        self.assertEqual(decided['confirmation'], self.recovery(decision, 'enrollment_decide', invitation_id=invitation_id)['confirmation'])
        for receipt in EnrollmentReceipt.objects.all():
            self.assertNotIn('confirmation', receipt.result)
        self.assertEqual(EnrollmentReceipt.objects.count(), 2)

    def test_reissue_confirmation_uses_original_route_not_new_invitation(self):
        issued = self.post(self.invites, self.issue_body())
        original = issued['invitation']['id']
        body = {'request_id':str(uuid.uuid4()), 'action':'reissue', 'expected_revision':1, 'reason':'새 초대'}
        result = self.post(self.invites+original+'/decision/', body)
        self.assertNotEqual(result['invitation']['id'], original)
        self.assert_confirmation(result, body, 'enrollment_decide', invitation_id=original)
        self.assertEqual(result['confirmation'], self.recovery(body, 'enrollment_decide', invitation_id=original)['confirmation'])
        self.recovery(body, 'enrollment_decide', invitation_id=result['invitation']['id'], status=409)

    def test_not_recorded_confirmation_does_not_create_a_receipt_or_apply_command(self):
        body = self.body()
        before = self.db_snapshot()
        result = self.recovery(body)
        self.assertEqual(result['state'], 'not_recorded')
        self.assertIsNone(result['committed_at'])
        self.assert_confirmation(result, body)
        self.assertEqual(before, self.db_snapshot())

    def test_actor_and_event_are_bound_without_exposing_another_receipt(self):
        body = self.body()
        original = self.post(self.base+'actions/', body)
        self.client.force_authenticate(self.assistant)
        other_actor = self.recovery(body)
        self.assertEqual(other_actor['state'], 'not_recorded')
        self.assert_confirmation(other_actor, body, actor=self.assistant)
        self.assertNotEqual(original['confirmation'], other_actor['confirmation'])
        self.client.force_authenticate(self.teacher)
        another = Event.objects.create(owner=self.teacher, name='Other synthetic event')
        other_event = self.recovery(body, event=another)
        self.assertEqual(other_event['state'], 'not_recorded')
        self.assert_confirmation(other_event, body, event=another)
        self.assertNotEqual(original['confirmation'], other_event['confirmation'])

    def test_changed_command_and_cross_event_enrollment_are_conflicts_without_confirmation(self):
        body = self.body()
        self.post(self.base+'actions/', body)
        changed = {**body, 'instruction':'다른 지시'}
        self.recovery(changed, status=409)
        self.post(self.base+'actions/', changed, status=409)
        issue = self.issue_body()
        self.post(self.invites, issue)
        self.recovery({**issue, 'display_name':'다른 표시'}, 'enrollment_issue', status=409)
        another = Event.objects.create(owner=self.teacher, name='Other synthetic event')
        self.recovery(issue, 'enrollment_issue', event=another, status=409)

    def test_wrong_actor_header_and_revoked_or_foreign_actor_never_receive_confirmation(self):
        body = self.body()
        self.post(self.base+'actions/', body)
        response = self.client.post(self.base+'recovery/', {'kind':'gather','command':body}, format='json', HTTP_X_WORKFLOW_ACTOR=str(self.assistant.pk))
        self.assertEqual(response.status_code, 403)
        self.assertNotIn('confirmation', response.data)
        for actor in [self.student, self.outsider]:
            self.client.force_authenticate(actor)
            self.recovery(body, status=404)
            self.post(self.base+'actions/', body, status=404)
        self.client.force_authenticate(self.assistant)
        Membership.objects.filter(event=self.event, user=self.assistant).update(active=False)
        self.recovery(body, status=404)
        self.client.force_authenticate(None)
        self.recovery(body, status=403)

    def test_student_ack_confirmation_is_bound_to_student(self):
        created = self.post(self.base+'actions/', self.body())
        self.client.force_authenticate(self.student)
        body = self.body('ack', round_id=created['round_id'])
        result = self.post(self.base+'actions/', body)
        self.assert_confirmation(result, body, actor=self.student)
        self.assertEqual(result['confirmation'], self.recovery(body)['confirmation'])
        self.assertIsNone(Target.objects.get(round_id=created['round_id']).confirmed_at)

    def test_lookup_after_event_end_confirms_original_without_reapplying_it(self):
        body = self.body()
        original = self.post(self.base+'actions/', body)
        EventState.objects.filter(event=self.event).update(ended_at=timezone.now())
        before = self.db_snapshot()
        lookup = self.recovery(body)
        self.assertEqual(lookup['state'], 'committed')
        self.assertEqual(original['confirmation'], lookup['confirmation'])
        self.assertEqual(before, self.db_snapshot())

    def test_malformed_lookup_or_direct_input_has_no_confirmation(self):
        self.recovery(self.body(), 'unknown', status=400)
        self.recovery({'request_id':'invalid'}, status=400)
        self.post(self.base+'actions/', {**self.body(), 'unexpected':True}, status=400)
        self.post(self.invites, {**self.issue_body(), 'token':'not-allowed'}, status=400)
