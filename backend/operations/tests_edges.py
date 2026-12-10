"""Independent adversarial HTTP/PG tests for operations (no browser or Android).

Expected behavior comes from the phase-3 contract, not a copy of service branches.
All users/events/observations are synthetic and owned by the Django test database.
"""
import copy
import hashlib
import json
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from unittest import skipUnless
from unittest.mock import patch

from django.contrib.auth import get_user_model
from django.db import connection, connections, transaction
from django.test import TestCase, TransactionTestCase
from django.utils import timezone
from rest_framework.test import APIClient

from gatherings.models import EventState, Membership, Receipt, Round, Target
from observations.device_auth import issue_credential
from observations.models import DeviceCredential, Event, Observation, Source
from risk_reviews.models import AdapterRun, RiskResult
from .models import OperationReceipt, ParticipantSourceLink, SafetyAction, SafetyCase


def digest(command):
    return hashlib.sha256(json.dumps(command, sort_keys=True, separators=(',', ':'), ensure_ascii=True).encode()).hexdigest()


class EdgeFixture:
    def setUp(self):
        users = get_user_model()
        self.owner = users.objects.create_user('edges-owner')
        self.teacher = users.objects.create_user('edges-teacher')
        self.student = users.objects.create_user('edges-student')
        self.sibling = users.objects.create_user('edges-sibling')
        self.outsider = users.objects.create_user('edges-staff', is_staff=True)
        self.other_owner = users.objects.create_user('edges-other-owner')
        self.event = Event.objects.create(owner=self.owner, name='Synthetic edge event')
        self.other = Event.objects.create(owner=self.other_owner, name='Synthetic other event')
        self.member = Membership.objects.create(event=self.event, user=self.student, role='student', display_name='Same synthetic name')
        self.sibling_member = Membership.objects.create(event=self.event, user=self.sibling, role='student', display_name='Same synthetic name')
        self.teacher_member = Membership.objects.create(event=self.event, user=self.teacher, role='teacher', display_name='Synthetic assistant')
        self.other_member = Membership.objects.create(event=self.other, user=self.student, role='student', display_name='Other event membership')

    def path(self, event=None, suffix='commands/'):
        return f'/api/operations/events/{(event or self.event).pk}/{suffix}'

    def body(self, action, **values):
        return dict(action=action, request_id=str(uuid.uuid4()), **values)

    def request(self, actor, body=None, event=None, suffix='commands/', status=200, header=None):
        client = APIClient()
        client.force_authenticate(actor)
        headers = {'HTTP_X_WORKFLOW_ACTOR': str(actor.pk if header is None else header)}
        response = (client.get(self.path(event, suffix), **headers) if body is None else
                    client.post(self.path(event, suffix), copy.deepcopy(body), format='json', **headers))
        self.assertEqual(response.status_code, status, getattr(response, 'data', None))
        return response.data

    def recover(self, actor, command, event=None, status=200):
        return self.request(actor, {'kind': 'operations', 'command': command}, event, 'recovery/', status)

    def case(self, actor=None, event=None, **values):
        body = self.body('open_sos', **values)
        result = self.request(actor or self.student, body, event)
        return body, result, SafetyCase.objects.get(pk=result['case_id'])

    def step(self, case, action, actor=None, **values):
        case.refresh_from_db()
        body = self.body(action, case_id=str(case.pk), expected_revision=case.revision, **values)
        result = self.request(actor or self.teacher, body)
        case.refresh_from_db()
        return body, result

    def resolved(self, case):
        self.step(case, 'acknowledge')
        self.step(case, 'record_action', action_code='checking', note='Synthetic teacher checked the situation')
        self.step(case, 'confirm_physical', verified=True, note='Synthetic direct in-person check')
        self.step(case, 'resolve', verified=True, resolution_code='directly_checked', note='Synthetic explicit resolution')

    def source(self, event=None, modality='video'):
        return Source.objects.create(event=event or self.event, device_label='Synthetic metadata only',
                                     kind='development', modality=modality, subject_ref='Same synthetic name')

    def counts(self):
        return tuple(model.objects.count() for model in (SafetyCase, SafetyAction, OperationReceipt, ParticipantSourceLink, EventState))

    def ready_to_close(self):
        """Build the precondition through the existing gathering public HTTP API."""
        def gathering(action, **values):
            state = EventState.objects.filter(event=self.event).first()
            body = self.body(action, expected_revision=state.revision if state else 0, **values)
            client = APIClient(); client.force_authenticate(self.owner)
            response = client.post(f'/api/gather/events/{self.event.pk}/actions/', body, format='json',
                                   HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))
            self.assertEqual(response.status_code, 200, response.data)
            return response.data
        opened = gathering('create', place='Synthetic gate', instruction='Synthetic last gathering')
        for target in Target.objects.filter(round_id=opened['round_id']):
            gathering('confirm', round_id=opened['round_id'], target_id=str(target.pk))
        gathering('complete', round_id=opened['round_id'])
        gathering('start', preparation_confirmed=True)
        return EventState.objects.get(event=self.event)

    def close(self, expected=None):
        state = EventState.objects.get(event=self.event)
        body = self.body('end_event', expected_revision=state.revision if expected is None else expected, verified=True)
        client = APIClient(); client.force_authenticate(self.owner)
        return client.post(f'/api/gather/events/{self.event.pk}/actions/', body, format='json', HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))


class OperationAdversarialTests(EdgeFixture, TestCase):
    def test_manual_sos_needs_no_device_round_observation_or_ai_and_never_runs_adapter(self):
        self.assertFalse(Source.objects.exists()); self.assertFalse(Round.objects.exists())
        with ExitStack() as stack:
            mocks = [stack.enter_context(patch(name, side_effect=AssertionError('Manual SOS must never invoke AI'))) for name in (
                'risk_reviews.adapters.DisconnectedAdapter.evaluate', 'risk_reviews.adapters.FixtureAdapter.evaluate',
                'risk_reviews.runner.run_adapter', 'risk_reviews.services.save_result')]
            _, result, case = self.case(message='Synthetic help without device')
            self.assertEqual(result['case']['state'], 'open')
            self.assertEqual(case.member_id, self.member.pk)
            for mock in mocks: mock.assert_not_called()
        self.assertFalse(Source.objects.exists()); self.assertFalse(Observation.objects.exists())
        self.assertFalse(AdapterRun.objects.exists()); self.assertFalse(RiskResult.objects.exists())

    def test_inactive_owner_does_not_disable_active_student_or_assistant_teacher(self):
        get_user_model().objects.filter(pk=self.owner.pk).update(is_active=False)
        _, _, case = self.case()
        self.step(case, 'acknowledge', actor=self.teacher)
        self.request(self.teacher, suffix='snapshot/')
        self.request(self.owner, self.body('open_call', member_id=self.member.pk, message='Inactive owner'), status=404)
        self.assertEqual(SafetyCase.objects.count(), 1)

    def test_actor_event_and_same_name_students_are_never_interchangeable(self):
        _, first, case = self.case(message='Private synthetic A')
        self.case(actor=self.sibling, message='Private synthetic B')
        self.request(self.student, suffix=f'cases/{case.pk}/')
        for actor, event in ((self.sibling, self.event), (self.outsider, self.event), (self.other_owner, self.event), (self.student, self.other)):
            with self.subTest(actor=actor.pk, event=event.pk):
                self.request(actor, event=event, suffix=f'cases/{case.pk}/', status=404)
        own = self.request(self.student, suffix='snapshot/')
        self.assertNotIn('Private synthetic B', json.dumps(own))
        self.assertNotIn(str(self.sibling.pk), [str(x.get('user_id')) for x in own.get('members', [])])
        before = self.counts()
        spoof = self.body('open_sos', member_id=self.sibling_member.pk, message='Spoof')
        self.request(self.student, spoof, status=400)
        self.assertEqual(before, self.counts())
        self.assertEqual(first['case_id'], str(case.pk))

    def test_workflow_actor_mismatch_rejects_even_current_authorized_student(self):
        before = self.counts()
        self.request(self.student, self.body('open_sos'), status=403, header=self.sibling.pk)
        self.assertEqual(before, self.counts())

    def test_valid_device_bearer_is_not_a_student_or_teacher_session(self):
        source = self.source()
        _, token, _ = issue_credential(source.pk, self.owner, {'request_id': str(uuid.uuid4()), 'label': 'Synthetic only', 'ttl_minutes': 10})
        client = APIClient(); before = self.counts()
        response = client.post(self.path(), self.body('open_sos'), format='json', HTTP_AUTHORIZATION='Bearer ' + token)
        self.assertEqual(response.status_code, 403)
        self.assertEqual(before, self.counts())

    def test_teacher_member_cannot_link_sources_or_gain_raw_owner_only_data(self):
        source = self.source()
        self.request(self.teacher, self.body('link_source', source_id=str(source.pk), member_id=self.member.pk,
                                           verified=True, reason='Synthetic check'), status=404)
        client = APIClient(); client.force_authenticate(self.teacher)
        self.assertEqual(client.get(f'/api/input/events/{self.event.pk}/sources/').status_code, 404)
        self.assertFalse(ParticipantSourceLink.objects.exists())

    def test_source_link_is_event_scoped_and_permanently_bound_after_retirement(self):
        source = self.source(); other_source = self.source(self.other)
        for sid, member in ((source.pk, self.other_member.pk), (other_source.pk, self.member.pk)):
            self.request(self.owner, self.body('link_source', source_id=str(sid), member_id=member, verified=True, reason='Wrong event'), status=404)
        created = self.request(self.owner, self.body('link_source', source_id=str(source.pk), member_id=self.member.pk, verified=True, reason='Synthetic attribution'))
        link = ParticipantSourceLink.objects.get(pk=created['link_id'])
        retire = self.body('retire_source_link', link_id=str(link.pk), expected_link_revision=link.revision, reason='Synthetic retirement')
        self.request(self.owner, retire)
        before = self.counts()
        for member in (self.member, self.sibling_member):
            self.request(self.owner, self.body('link_source', source_id=str(source.pk), member_id=member.pk, verified=True, reason='Must use new source'), status=409)
        self.assertEqual(before, self.counts()); link.refresh_from_db()
        self.assertEqual(link.member_id, self.member.pk); self.assertEqual(link.source_id, source.pk)

    def test_link_and_retirement_preserve_preexisting_observation_and_device_credential(self):
        source = self.source()
        credential, _, _ = issue_credential(source.pk, self.owner, {'request_id': str(uuid.uuid4()), 'label': 'Synthetic device', 'ttl_minutes': 10})
        Observation.objects.create(source=source, producer=self.owner, request_id=uuid.uuid4(), fingerprint='a' * 64,
                                   received_at=timezone.now(), status='missing', payload=None)
        original_observations = list(Observation.objects.values())
        original_source = Source.objects.values().get(pk=source.pk)
        original_credential = DeviceCredential.objects.values().get(pk=credential.pk)
        created = self.request(self.owner, self.body('link_source', source_id=str(source.pk), member_id=self.member.pk, verified=True, reason='No retrospective relabel'))
        link = ParticipantSourceLink.objects.get(pk=created['link_id'])
        self.request(self.owner, self.body('retire_source_link', link_id=str(link.pk), expected_link_revision=link.revision, reason='Retain historical attribution'))
        self.assertEqual(list(Observation.objects.values()), original_observations)
        self.assertEqual(Source.objects.values().get(pk=source.pk), original_source)
        self.assertEqual(DeviceCredential.objects.values().get(pk=credential.pk), original_credential)

    def test_replay_and_lookup_recheck_current_action_role_before_disclosing_receipt(self):
        body, _, case = self.case()
        before = self.counts()
        for change in ({'active': False}, {'active': True, 'role': 'teacher'}):
            Membership.objects.filter(pk=self.member.pk).update(**change)
            self.request(self.student, body, status=404)
            self.recover(self.student, body, status=404)
            self.assertEqual(self.counts(), before)
        Membership.objects.filter(pk=self.member.pk).update(active=True, role='student')
        replay = self.request(self.student, body)
        self.assertTrue(replay['replayed']); self.assertEqual(replay['case_id'], str(case.pk))
        action, _ = self.step(case, 'acknowledge')
        before = self.counts(); Membership.objects.filter(pk=self.teacher_member.pk).update(role='student')
        self.request(self.teacher, action, status=404); self.recover(self.teacher, action, status=404)
        self.assertEqual(before, self.counts())

    def test_user_deactivation_is_rechecked_even_with_a_stale_authenticated_user_object(self):
        body, _, _ = self.case(); before = self.counts()
        get_user_model().objects.filter(pk=self.student.pk).update(is_active=False)
        self.request(self.student, body, status=404); self.recover(self.student, body, status=404)
        self.assertEqual(before, self.counts())

    def test_same_actor_uuid_cannot_cross_event_body_or_action_but_other_actor_is_independent(self):
        body, first, case = self.case(message='Original immutable body')
        before = self.counts()
        self.request(self.student, body, event=self.other, status=409)
        self.request(self.student, {**body, 'message': 'Changed body'}, status=409)
        self.recover(self.student, {**body, 'message': 'Changed body'}, status=409)
        self.request(self.student, {'action': 'display_reported', 'request_id': body['request_id'],
                                  'case_id': str(case.pk), 'expected_revision': case.revision}, status=409)
        self.assertEqual(before, self.counts())
        sibling = self.request(self.sibling, body)
        self.assertNotEqual(first['case_id'], sibling['case_id'])
        self.assertEqual(OperationReceipt.objects.filter(request_id=body['request_id']).count(), 2)

    def test_raw_confirmation_binds_exact_actor_event_uuid_kind_and_unicode_body(self):
        body, _, case = self.case(message='가😀\x7f\n"\\')
        before = self.counts(); result = self.recover(self.student, body)
        c = result['confirmation']
        self.assertEqual(c, {'version': 'workflow-confirmation-v039', 'actor_id': self.student.pk,
                            'event_id': str(self.event.pk), 'request_id': body['request_id'],
                            'kind': 'operations', 'command_digest': digest(body)})
        self.assertEqual(result['state'], 'committed'); self.assertIsNotNone(result['committed_at'])
        self.assertEqual(before, self.counts()); self.assertEqual(SafetyCase.objects.get(pk=case.pk).revision, case.revision)

    def test_ordering_is_authenticated_read_only_evidence_and_never_an_automatic_settlement(self):
        _, _, case = self.case()
        unreceived = self.body('record_action', case_id=str(case.pk), expected_revision=case.revision,
                               action_code='checking', note='Delayed immutable command')
        acknowledged, _ = self.step(case, 'acknowledge')
        before = self.counts(); result = self.recover(self.teacher, unreceived)
        self.assertEqual(result['state'], 'not_recorded'); self.assertIsNone(result['committed_at'])
        self.assertEqual(result['ordering'], {'case_id': str(case.pk), 'expected_revision': unreceived['expected_revision'],
                                            'current_revision': case.revision, 'blocked_for_new_command': False, 'reason': 'past_revision'})
        self.assertEqual(result['confirmation']['command_digest'], digest(unreceived))
        self.assertEqual(before, self.counts())
        self.request(self.teacher, unreceived, status=409)
        for revision, reason in ((case.revision, 'same_revision_unknown'), (case.revision + 1, 'revision_ahead')):
            command = {**unreceived, 'request_id': str(uuid.uuid4()), 'expected_revision': revision}
            unknown = self.recover(self.teacher, command)
            self.assertTrue(unknown['ordering']['blocked_for_new_command']); self.assertEqual(unknown['ordering']['reason'], reason)
        committed = self.recover(self.teacher, acknowledged)
        self.assertEqual(committed['state'], 'committed'); self.assertFalse(committed['ordering']['blocked_for_new_command'])
        self.assertEqual(before, self.counts())

    def test_ack_display_and_student_reply_never_substitute_for_physical_resolution(self):
        _, _, case = self.case()
        self.step(case, 'display_reported', actor=self.student)
        self.step(case, 'respond', actor=self.student, response='seen')
        self.step(case, 'acknowledge')
        for action, extra in (('resolve', {'verified': True, 'resolution_code': 'directly_checked', 'note': 'Cannot skip physical check'}),
                              ('confirm_physical', {'verified': True, 'note': 'Cannot skip teacher action'})):
            before = self.counts()
            self.request(self.teacher, self.body(action, case_id=str(case.pk), expected_revision=case.revision, **extra), status=409)
            self.assertEqual(before, self.counts())
        case.refresh_from_db(); self.assertNotEqual(case.state, 'resolved')

    def test_resolved_case_receipt_replay_and_late_response_cannot_reopen_or_rewrite_resolution(self):
        self.ready_to_close(); original, _, case = self.case(); self.resolved(case)
        resolved = SafetyCase.objects.values().get(pk=case.pk)
        closing = self.close(); self.assertEqual(closing.status_code, 200, closing.data)
        state = EventState.objects.get(event=self.event); frozen = copy.deepcopy(state.closure_snapshot); ended = state.ended_at
        historical = list(SafetyAction.objects.filter(case=case).order_by('case_revision').values())
        self.step(case, 'respond', actor=self.student, response='coming')
        self.step(case, 'display_reported', actor=self.student)
        replay = self.request(self.student, original)
        self.assertTrue(replay['replayed']); case.refresh_from_db(); state.refresh_from_db()
        self.assertEqual(case.state, 'resolved')
        now = SafetyCase.objects.values().get(pk=case.pk)
        for key in ('resolved_at', 'resolved_by_id', 'resolution_code', 'resolution_note', 'physical_confirmed_at', 'physical_confirmed_by_id'):
            self.assertEqual(now[key], resolved[key], key)
        self.assertEqual(list(SafetyAction.objects.filter(pk__in=[x['id'] for x in historical]).order_by('case_revision').values()), historical)
        self.assertEqual(state.closure_snapshot, frozen); self.assertEqual(state.ended_at, ended)
        self.assertTrue(case.response_after_event_end); self.assertTrue(case.response_after_case_resolution)
        late_actions = SafetyAction.objects.filter(case=case, case_revision__gt=resolved['revision'])
        self.assertEqual(late_actions.count(), 2)
        self.assertTrue(all(a.after_event_end and a.after_case_resolution for a in late_actions))

    def test_end_blocker_and_late_sos_preserve_closure_targets_and_original_receipts(self):
        self.ready_to_close(); _, _, case = self.case()
        rejected = self.close(); self.assertEqual(rejected.status_code, 409, rejected.data)
        self.assertIn('unresolved_operations', str(rejected.data))
        self.resolved(case); closed = self.close(); self.assertEqual(closed.status_code, 200, closed.data)
        state = EventState.objects.get(event=self.event)
        frozen, ended = copy.deepcopy(state.closure_snapshot), state.ended_at
        targets = list(Target.objects.values()); receipts = list(Receipt.objects.values())
        _, result, late = self.case(message='Synthetic report arriving after closure')
        self.assertEqual(result['case']['stage_at_open'], 'closed_late')
        self.step(late, 'acknowledge'); state.refresh_from_db()
        self.assertEqual(state.ended_at, ended); self.assertEqual(state.closure_snapshot, frozen)
        self.assertEqual(list(Target.objects.values()), targets); self.assertEqual(list(Receipt.objects.values()), receipts)
        self.request(self.teacher, self.body('open_call', member_id=self.member.pk, message='Closed event call'), status=409)

    def test_strict_boolean_revisions_verified_and_unknown_fields_reject_without_writes(self):
        _, _, case = self.case(); source = self.source()
        samples = [self.body('acknowledge', case_id=str(case.pk), expected_revision=value) for value in (True, False, 1.0, '1', -1)]
        samples += [self.body('link_source', source_id=str(source.pk), member_id=self.member.pk, verified=value, reason='Synthetic') for value in (1, 'true', False)]
        samples += [self.body('link_source', source_id=str(source.pk), member_id=True, verified=True, reason='Synthetic'),
                    self.body('open_sos', source_id=str(source.pk)), self.body('open_sos', actor_id=self.owner.pk)]
        for command in samples:
            with self.subTest(command=command):
                actor = self.student if command['action'] == 'open_sos' else self.owner
                before = self.counts(); self.request(actor, command, status=400); self.assertEqual(before, self.counts())

    def test_raw_json_duplicates_nonfinite_depth_size_and_message_boundary(self):
        client = APIClient(); client.force_authenticate(self.student)
        request_id = str(uuid.uuid4())
        samples = ['{"action":"open_sos","request_id":"%s","request_id":"%s"}' % (request_id, uuid.uuid4()),
                   '{"action":"open_sos","request_id":"%s","message":NaN}' % request_id,
                   json.dumps(self.body('open_sos', message='가' * 501)),
                   json.dumps(self.body('open_sos', message='x' * 33000)),
                   '{"action":"open_sos","request_id":"%s","message":' % request_id + '[' * 40 + '0' + ']' * 40 + '}']
        for raw in samples:
            before = self.counts()
            response = client.post(self.path(), raw, content_type='application/json', HTTP_X_WORKFLOW_ACTOR=str(self.student.pk))
            self.assertEqual(response.status_code, 400, getattr(response, 'data', None)); self.assertEqual(before, self.counts())
        self.case(message='가' * 500)

    def test_receipt_write_failure_rolls_back_new_case_action_and_event_state(self):
        before = self.counts(); original_event = Event.objects.values().get(pk=self.event.pk)
        body = self.body('open_sos', message='Simulated interruption before receipt commit')
        with patch('operations.services.OperationReceipt.objects.create', side_effect=RuntimeError('synthetic receipt failure')):
            with self.assertRaisesRegex(RuntimeError, 'synthetic receipt failure'):
                self.request(self.student, body)
        self.assertEqual(self.counts(), before)
        self.assertEqual(Event.objects.values().get(pk=self.event.pk), original_event)
        result = self.recover(self.student, body)
        self.assertEqual(result['state'], 'not_recorded'); self.assertIsNone(result['committed_at'])
        self.assertIsNone(result['ordering']); self.assertEqual(self.counts(), before)
        retried = self.request(self.student, body)
        self.assertFalse(retried['replayed']); self.assertEqual(SafetyCase.objects.count(), 1)

    def test_receipt_write_failure_rolls_back_case_mutation_and_preserves_prior_evidence(self):
        _, _, case = self.case(); before = self.counts()
        original_case = SafetyCase.objects.values().get(pk=case.pk)
        original_actions = list(SafetyAction.objects.values()); original_receipts = list(OperationReceipt.objects.values())
        state = EventState.objects.values().get(event=self.event)
        body = self.body('acknowledge', case_id=str(case.pk), expected_revision=case.revision)
        with patch('operations.services.OperationReceipt.objects.create', side_effect=RuntimeError('synthetic receipt failure')):
            with self.assertRaisesRegex(RuntimeError, 'synthetic receipt failure'):
                self.request(self.teacher, body)
        self.assertEqual(self.counts(), before)
        self.assertEqual(SafetyCase.objects.values().get(pk=case.pk), original_case)
        self.assertEqual(list(SafetyAction.objects.values()), original_actions)
        self.assertEqual(list(OperationReceipt.objects.values()), original_receipts)
        self.assertEqual(EventState.objects.values().get(event=self.event), state)

    def test_case_and_action_pagination_preserves_all_51_rows_and_total_unresolved_count(self):
        case_ids = {str(self.case()[2].pk) for _ in range(51)}
        snapshot = self.request(self.teacher, suffix='snapshot/')
        self.assertEqual(snapshot['unresolved_count'], 51)
        self.assertEqual(len(snapshot['cases']), 50); self.assertTrue(snapshot['cases_has_more'])
        first = self.request(self.teacher, suffix='cases/')
        second = self.request(self.teacher, suffix=f"cases/?before={first['next_cursor']}")
        self.assertTrue(first['has_more']); self.assertFalse(second['has_more'])
        self.assertEqual(second['unresolved_count'], 51)
        ids = [x['id'] for page in (first, second) for x in page['results']]
        self.assertEqual(set(ids), case_ids); self.assertEqual(len(ids), len(set(ids)))
        case = SafetyCase.objects.get(pk=ids[0])
        for _ in range(50): self.step(case, 'display_reported', actor=self.student)
        detail = self.request(self.student, suffix=f'cases/{case.pk}/')
        tail = self.request(self.student, suffix=f"cases/{case.pk}/?before={detail['next_cursor']}")
        revisions = [a['revision'] for page in (detail, tail) for a in page['actions']]
        self.assertEqual(revisions, list(range(51, 0, -1)))
        self.assertFalse(tail['has_more']); self.assertIsNone(tail['next_cursor'])
        self.request(self.sibling, suffix=f"cases/{case.pk}/?before={detail['next_cursor']}", status=404)

    def test_source_disabled_and_ineligible_member_cannot_be_linked_or_inferred_from_name(self):
        source = self.source(); snapshot = self.request(self.owner, suffix='snapshot/')
        self.assertEqual(snapshot['links'], [])
        body = self.body('link_source', source_id=str(source.pk), member_id=self.member.pk, verified=True, reason='Explicit verified mapping')
        before = self.counts()
        Source.objects.filter(pk=source.pk).update(enabled=False)
        self.request(self.owner, body, status=409); self.assertEqual(self.counts(), before)
        Source.objects.filter(pk=source.pk).update(enabled=True)
        for change in ({'active': False}, {'active': True, 'role': 'teacher'}):
            Membership.objects.filter(pk=self.member.pk).update(**change)
            self.request(self.owner, body, status=404); self.assertEqual(self.counts(), before)
        Membership.objects.filter(pk=self.member.pk).update(active=True, role='student')
        get_user_model().objects.filter(pk=self.student.pk).update(is_active=False)
        self.request(self.owner, body, status=404); self.assertEqual(self.counts(), before)

    def test_note_reason_revision_and_member_integer_limits_reject_without_evidence_writes(self):
        _, _, case = self.case(); source = self.source()
        samples = [self.body('acknowledge', case_id=str(case.pk), expected_revision=value) for value in (0, 2147483647, 2**64)]
        samples += [self.body('record_action', case_id=str(case.pk), expected_revision=case.revision,
                             action_code='checking', note=value) for value in ('', '  ', 'x' * 1001, None, True)]
        samples += [self.body('link_source', source_id=str(source.pk), member_id=self.member.pk,
                             verified=True, reason=value) for value in ('', '  ', 'x' * 301, None, True)]
        samples += [self.body('open_call', member_id=value, message='Synthetic') for value in (0, -1, 1.0, '1', 2**63)]
        for body in samples:
            with self.subTest(body=body):
                before = self.counts(); self.request(self.owner, body, status=400); self.assertEqual(self.counts(), before)


@skipUnless(connection.vendor == 'postgresql', 'Separate PostgreSQL connections and lock observations required')
class OperationPostgresEdges(EdgeFixture, TransactionTestCase):
    def concurrent(self, jobs):
        barrier = threading.Barrier(len(jobs))
        def run(job):
            connections.close_all()
            try:
                actor, path, body = job
                client = APIClient(); client.raise_request_exception = False
                client.force_authenticate(get_user_model().objects.get(pk=actor))
                barrier.wait(10)
                response = client.post(path, body, format='json', HTTP_X_WORKFLOW_ACTOR=str(actor))
                return response.status_code, getattr(response, 'data', {})
            finally:
                connections.close_all()
        with ThreadPoolExecutor(max_workers=len(jobs)) as executor:
            return list(executor.map(run, jobs))

    def ordered(self, first, waiting_actor, waiting_path, waiting_body):
        """Observe the second request blocked at a real PG lock, then commit first."""
        application = 'op-edge-' + uuid.uuid4().hex
        started = threading.Event()
        def wait_request():
            connections.close_all()
            try:
                with connection.cursor() as cursor:
                    cursor.execute("SELECT set_config('application_name', %s, false)", [application])
                    cursor.execute("SELECT set_config('lock_timeout', '10000', false)")
                client = APIClient(); client.raise_request_exception = False
                client.force_authenticate(get_user_model().objects.get(pk=waiting_actor.pk)); started.set()
                result = client.post(waiting_path, waiting_body, format='json', HTTP_X_WORKFLOW_ACTOR=str(waiting_actor.pk))
                return result.status_code, getattr(result, 'data', {})
            finally:
                connections.close_all()
        with ThreadPoolExecutor(max_workers=1) as executor:
            with transaction.atomic():
                Event.objects.select_for_update().get(pk=self.event.pk)
                future = executor.submit(wait_request)
                self.assertTrue(started.wait(5))
                deadline = time.monotonic() + 5; blocked = False
                while time.monotonic() < deadline and not future.done():
                    with connection.cursor() as cursor:
                        cursor.execute('SELECT pg_stat_clear_snapshot()')
                        cursor.execute("SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE application_name=%s AND wait_event_type='Lock')", [application])
                        blocked = cursor.fetchone()[0]
                    if blocked: break
                    time.sleep(.02)
                self.assertTrue(blocked, 'The competing API must really wait on the event lock')
                first_result = first()
            return first_result, future.result(timeout=12)

    def test_same_sos_uuid_concurrently_creates_one_case_action_and_receipt(self):
        body = self.body('open_sos', message='Concurrent identical request')
        replies = self.concurrent([(self.student.pk, self.path(), body)] * 2)
        self.assertEqual([x[0] for x in replies], [200, 200], replies)
        self.assertEqual(sum(x[1]['replayed'] for x in replies), 1)
        self.assertEqual((SafetyCase.objects.count(), SafetyAction.objects.count(), OperationReceipt.objects.count()), (1, 1, 1))

    def test_same_actor_uuid_across_events_rolls_back_the_losing_case_and_action(self):
        body = self.body('open_sos', message='Cross-event concurrent UUID collision')
        replies = self.concurrent([(self.student.pk, self.path(event), body) for event in (self.event, self.other)])
        self.assertEqual(sorted(x[0] for x in replies), [200, 409], replies)
        self.assertEqual((SafetyCase.objects.count(), SafetyAction.objects.count(), OperationReceipt.objects.count()), (1, 1, 1))

    def test_two_teacher_commands_at_same_revision_preserve_exactly_one_successful_action(self):
        _, _, case = self.case()
        jobs = [(actor.pk, self.path(), self.body('acknowledge', case_id=str(case.pk), expected_revision=case.revision)) for actor in (self.owner, self.teacher)]
        replies = self.concurrent(jobs)
        self.assertEqual(sorted(x[0] for x in replies), [200, 409], replies)
        case.refresh_from_db(); self.assertEqual(case.revision, 2)
        self.assertEqual(SafetyAction.objects.filter(case=case).count(), 2)

    def test_end_commits_first_waiting_sos_is_late_and_cannot_rewrite_frozen_closure(self):
        self.ready_to_close(); sos = self.body('open_sos', message='Waiting behind closure')
        captured = {}
        def first():
            response = self.close(); self.assertEqual(response.status_code, 200, response.data)
            state = EventState.objects.get(event=self.event)
            captured['snapshot'], captured['ended'] = copy.deepcopy(state.closure_snapshot), state.ended_at
        _, reply = self.ordered(first, self.student, self.path(), sos)
        self.assertEqual(reply[0], 200, reply); self.assertEqual(reply[1]['case']['stage_at_open'], 'closed_late')
        state = EventState.objects.get(event=self.event)
        self.assertEqual(state.closure_snapshot, captured['snapshot']); self.assertEqual(state.ended_at, captured['ended'])

    def test_sos_commits_first_waiting_end_with_current_revision_is_blocked_by_unresolved_case(self):
        ready = self.ready_to_close()
        closing = self.body('end_event', expected_revision=ready.revision + 1, verified=True)
        first = lambda: self.case(message='Arrived before closure')
        _, reply = self.ordered(first, self.owner, f'/api/gather/events/{self.event.pk}/actions/', closing)
        self.assertEqual(reply[0], 409, reply); self.assertIn('unresolved_operations', str(reply[1]))
        self.assertIsNone(EventState.objects.get(event=self.event).ended_at); self.assertEqual(SafetyCase.objects.count(), 1)

    def test_permission_revocation_while_lookup_waits_is_rechecked_after_event_lock(self):
        body, _, _ = self.case(); before = self.counts()
        for suffix, payload in (('recovery/', {'kind': 'operations', 'command': body}), ('commands/', body)):
            Membership.objects.filter(pk=self.member.pk).update(active=True)
            revoke = lambda: Membership.objects.filter(pk=self.member.pk).update(active=False)
            _, reply = self.ordered(revoke, self.student, self.path(suffix=suffix), payload)
            self.assertEqual(reply[0], 404, reply); self.assertEqual(before, self.counts())

    def test_source_assignment_rechecks_membership_when_revocation_commits_first(self):
        source = self.source(); body = self.body('link_source', source_id=str(source.pk), member_id=self.member.pk, verified=True, reason='Concurrent assignment')
        _, reply = self.ordered(lambda: Membership.objects.filter(pk=self.member.pk).update(active=False), self.owner, self.path(), body)
        self.assertEqual(reply[0], 404, reply); self.assertFalse(ParticipantSourceLink.objects.exists()); self.assertFalse(OperationReceipt.objects.exists())
