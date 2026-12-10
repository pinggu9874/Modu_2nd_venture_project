"""v039: identity approval is separate from current physical attendance.

Use synthetic identities only. These assertions are safety acceptance checks,
not characterization of the formerly permissive behavior.
"""
import copy
import io
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from unittest import skipUnless
from unittest.mock import patch

from django.contrib.auth import get_user_model
from django.core.management import call_command
from django.db import connection, connections
from django.test import TestCase, TransactionTestCase
from rest_framework.test import APIClient

from config.testing import retryable_database_error
from enrollment.models import EnrollmentReceipt
from observations.models import Event
from .models import EventState, Membership, Receipt, RosterChange, Round, Target


class ParticipationHelpers:
    def setUp(self):
        U = get_user_model()
        self.teacher = U.objects.create_user('attendance-owner')
        self.a = U.objects.create_user('attendance-present')
        self.b = U.objects.create_user('attendance-joiner')
        self.event = Event.objects.create(owner=self.teacher, name='Synthetic v039')
        self.member = Membership.objects.create(event=self.event, user=self.a,
            role='student', display_name='Synthetic A')
        self.base = f'/api/gather/events/{self.event.pk}/'
        self.join = f'/api/enrollment/events/{self.event.pk}/invitations/'
        self.round = None

    def post(self, path, body, actor=None, status=200):
        c = APIClient()
        c.force_authenticate(actor or self.teacher)
        response = c.post(path, copy.deepcopy(body), format='json')
        self.assertEqual(response.status_code, status, response.data)
        return response.data

    def revision(self):
        state = EventState.objects.filter(event=self.event).first()
        return state.revision if state else 0

    def body(self, action, **extra):
        return {'action': action, 'request_id': str(uuid.uuid4()),
                'expected_revision': self.revision(), **extra}

    def act(self, action, status=200, actor=None, **extra):
        return self.post(self.base+'actions/', self.body(action, **extra), actor, status)

    def roster(self, action, status=200, actor=None, **extra):
        body = self.body(action, round_id=str(self.round.pk), reason='Verified synthetic attendance',
                         verified=True, **extra)
        return self.post(self.base+'roster/actions/', body, actor, status)

    def state(self):
        c = APIClient(); c.force_authenticate(self.teacher)
        r = c.get(self.base); self.assertEqual(r.status_code, 200, r.data)
        return r.data

    def create(self):
        r = self.act('create', place='Synthetic gate', instruction='Meet teacher')
        self.round = Round.objects.get(pk=r['round_id'])
        return self.round

    def target(self, user=None):
        return self.round.targets.get(member__user=user or self.a)

    def confirm(self, user=None, **kw):
        return self.act('confirm', round_id=str(self.round.pk), target_id=str(self.target(user).pk), **kw)

    def complete(self, **kw):
        return self.act('complete', round_id=str(self.round.pk), **kw)

    def pending_approval(self, user=None):
        user = user or self.b
        issued = self.post(self.join, {'request_id':str(uuid.uuid4()), 'username':user.username,
            'display_name':'Synthetic new/rejoining', 'ttl_minutes':15,
            'expected_event_revision':self.revision()})
        claimed = self.post('/api/enrollment/claim/', {'request_id':str(uuid.uuid4()),
            'token':issued['token']}, actor=user)
        inv = claimed['invitation']
        url = self.join+inv['id']+'/decision/'
        body = {'request_id':str(uuid.uuid4()), 'action':'approve',
                'expected_revision':inv['revision'], 'physical_confirmed':True}
        return {'body':body, 'url':url}

    def approve(self, user=None):
        pending = self.pending_approval(user)
        return {**pending, 'response':self.post(pending['url'], pending['body'])}

    def revoke(self, approved):
        return self.post(approved['url'], {'request_id':str(uuid.uuid4()), 'action':'revoke',
            'expected_revision':approved['response']['invitation']['revision'],
            'reason':'Synthetic participation revoked'})

    def add_legacy_b(self):
        return Membership.objects.create(event=self.event, user=self.b, role='student', display_name='Synthetic B')


class ParticipationPolicyTests(ParticipationHelpers, TestCase):
    def test_new_approval_blocks_completion_until_included_and_physically_confirmed(self):
        self.create(); self.confirm(); self.approve()
        before = list(self.round.targets.values())
        state = self.state()
        self.assertFalse(state['round']['can_complete'])
        self.assertEqual(len(state['roster_mismatch']['not_in_round']), 1)
        self.assertEqual(self.complete(status=409)['code'], 'roster_mismatch')
        self.assertEqual(list(self.round.targets.values()), before)
        m = Membership.objects.get(event=self.event, user=self.b)
        self.roster('include_member', member_id=m.pk)
        self.assertEqual(self.complete(status=409)['code'], 'roster_mismatch')
        self.confirm(self.b); self.complete(); self.act('start', preparation_confirmed=True)

    def test_approval_after_completed_round_blocks_start_without_changing_snapshot(self):
        self.create(); self.confirm(); self.complete()
        self.round.refresh_from_db(); original = copy.deepcopy(self.round.completion_snapshot)
        self.approve()
        self.assertEqual(self.act('start', preparation_confirmed=True, status=409)['code'], 'roster_mismatch')
        self.round.refresh_from_db(); self.assertEqual(self.round.completion_snapshot, original)
        self.assertEqual(self.round.targets.count(), 1)
        self.create(); self.confirm(); self.confirm(self.b); self.complete()
        self.act('start', preparation_confirmed=True)

    def test_new_student_explicit_exclusion_can_complete_after_inclusion(self):
        for disposition in ('absent', 'departed'):
            with self.subTest(disposition=disposition):
                # Separate events keep each exclusion pathway independent.
                self.event = Event.objects.create(owner=self.teacher, name='Synthetic exclusion '+disposition)
                Membership.objects.create(event=self.event, user=self.a, role='student', display_name='A')
                self.base = f'/api/gather/events/{self.event.pk}/'
                self.join = f'/api/enrollment/events/{self.event.pk}/invitations/'
                self.create(); self.confirm(); self.approve()
                m = Membership.objects.get(event=self.event, user=self.b)
                self.roster('include_member', member_id=m.pk)
                self.roster('set_attendance', target_id=str(self.target(self.b).pk), disposition=disposition)
                m.refresh_from_db(); self.assertFalse(m.attendance_review_required)
                self.complete(); self.act('start', preparation_confirmed=True)

    def test_expected_or_late_edit_does_not_clear_attendance_review(self):
        self.approve(); self.create(); self.confirm()
        for disposition in ('expected', 'late'):
            with self.subTest(disposition=disposition):
                self.roster('set_attendance', target_id=str(self.target(self.b).pk), disposition=disposition)
                m = Membership.objects.get(event=self.event, user=self.b)
                self.assertTrue(m.attendance_review_required)
                self.assertFalse(self.state()['round']['can_complete'])
                self.assertEqual(self.complete(status=409)['code'], 'roster_mismatch')
        self.confirm(self.b); self.complete()

    def test_reapproval_resets_departed_membership_but_preserves_old_snapshot_and_target(self):
        m = self.add_legacy_b(); self.create(); self.confirm()
        self.roster('set_attendance', target_id=str(self.target(self.b).pk), disposition='departed')
        self.complete(); self.round.refresh_from_db()
        old_snapshot = copy.deepcopy(self.round.completion_snapshot)
        old_target = list(self.round.targets.values())
        old_audit = list(Receipt.objects.filter(event=self.event).values())
        m.refresh_from_db(); m.active=False; m.save(update_fields=['active'])
        approval = self.approve()
        m.refresh_from_db()
        self.assertEqual(m.disposition, 'expected'); self.assertTrue(m.attendance_review_required)
        receipt = EnrollmentReceipt.objects.get(request_id=approval['body']['request_id'])
        self.assertEqual(receipt.command['before']['membership']['disposition'], 'departed')
        self.assertFalse(receipt.command['before']['membership']['active'])
        self.assertTrue(receipt.result['membership']['attendance_review_required'])
        self.round.refresh_from_db()
        self.assertEqual(self.round.completion_snapshot, old_snapshot)
        self.assertEqual(list(self.round.targets.values()), old_target)
        self.assertEqual(list(Receipt.objects.filter(event=self.event).values()), old_audit)
        self.assertEqual(self.act('start', preparation_confirmed=True, status=409)['code'], 'roster_mismatch')

    def test_reapproval_open_old_absent_target_requires_fresh_reason_or_reinclusion(self):
        m = self.add_legacy_b(); self.create(); self.confirm()
        self.roster('set_attendance', target_id=str(self.target(self.b).pk), disposition='absent')
        m.active=False; m.save(update_fields=['active']); self.approve()
        self.assertEqual(self.confirm(self.b, status=409)['code'], 'not_required_target')
        self.roster('include_member', member_id=m.pk)
        self.assertIsNone(self.target(self.b).confirmed_at)
        m.refresh_from_db(); self.assertTrue(m.attendance_review_required)
        self.confirm(self.b); self.complete()

    def test_old_confirmed_target_reapproval_needs_new_physical_confirmation(self):
        m = self.add_legacy_b(); self.create(); self.confirm(); self.confirm(self.b)
        old_time = self.target(self.b).confirmed_at
        m.active=False; m.save(update_fields=['active']); self.approve()
        state = self.state()
        row = next(t for t in state['round']['targets'] if t['member_id']==m.pk)
        self.assertTrue(row['attendance_review_required']); self.assertIsNotNone(row['confirmed_at'])
        self.assertEqual(state['round']['counts']['confirmed'],1)
        self.assertFalse(state['round']['can_complete'])
        self.assertEqual(state['roster_mismatch']['invalid_targets'][0]['code'], 'participation_recheck_required')
        self.complete(status=409)
        result = self.confirm(self.b)
        audit = Receipt.objects.get(request_id=result['request_id'])
        self.assertEqual(audit.command['before']['confirmed_at'], old_time.isoformat())
        self.assertTrue(audit.command['before']['member_attendance_review_required'])
        self.assertGreaterEqual(self.target(self.b).confirmed_at, old_time)
        m.refresh_from_db(); self.assertFalse(m.attendance_review_required)
        self.complete()

    def test_replaying_old_confirmation_after_reapproval_cannot_clear_new_review(self):
        first = self.approve(); self.create(); self.confirm()
        body = self.body('confirm', round_id=str(self.round.pk), target_id=str(self.target(self.b).pk))
        committed = self.post(self.base+'actions/', body)
        self.revoke(first); self.approve()
        replay = self.post(self.base+'actions/', body)
        self.assertTrue(replay['replayed']); self.assertEqual(replay['committed_at'], committed['committed_at'])
        self.assertTrue(Membership.objects.get(event=self.event,user=self.b).attendance_review_required)
        self.complete(status=409)

    def test_replaying_old_approval_after_attendance_does_not_reset_review(self):
        approval = self.approve(); self.create(); self.confirm(self.b)
        replay = self.post(approval['url'], approval['body'])
        self.assertTrue(replay['receipt']['replayed'])
        self.assertFalse(Membership.objects.get(event=self.event,user=self.b).attendance_review_required)

    def test_undo_explicit_exclusion_restores_review_and_never_old_confirmation(self):
        self.approve(); self.create(); self.confirm()
        result = self.roster('set_attendance', target_id=str(self.target(self.b).pk), disposition='absent')
        self.roster('undo_change', change_id=result['change_id'])
        m = Membership.objects.get(event=self.event, user=self.b)
        self.assertTrue(m.attendance_review_required); self.assertEqual(m.disposition, 'expected')
        self.assertIsNone(self.target(self.b).confirmed_at)
        self.complete(status=409)

    def test_roster_undo_cannot_cross_new_approval_that_changed_review_state(self):
        approval = self.approve(); self.create(); self.confirm(self.b)
        change = self.roster('set_attendance', target_id=str(self.target(self.b).pk), disposition='absent')
        # Existing exclusion undo must not overwrite a newly approved membership.
        self.revoke(approval); self.approve()
        self.assertEqual(self.roster('undo_change', change_id=change['change_id'], status=409)['code'], 'subsequent_change')
        self.assertTrue(Membership.objects.get(event=self.event,user=self.b).attendance_review_required)

    def test_missing_reason_or_verification_and_student_role_cannot_clear_review(self):
        self.approve(); self.create()
        body = self.body('set_attendance', round_id=str(self.round.pk), target_id=str(self.target(self.b).pk),
                         disposition='absent', reason='', verified=True)
        self.post(self.base+'roster/actions/', body, status=400)
        self.post(self.base+'roster/actions/', {**body, 'reason':'Synthetic', 'verified':False}, status=400)
        self.post(self.base+'roster/actions/', {**body, 'reason':'Synthetic'}, actor=self.b, status=404)
        self.confirm(self.b, actor=self.b, status=404)
        self.assertTrue(Membership.objects.get(event=self.event,user=self.b).attendance_review_required)

    def test_stale_revision_or_failed_receipt_rolls_back_confirmation_and_review(self):
        self.approve(); self.create()
        body = self.body('confirm', round_id=str(self.round.pk), target_id=str(self.target(self.b).pk))
        self.post(self.base+'actions/', {**body, 'expected_revision':body['expected_revision']-1}, status=409)
        with patch('gatherings.services.Receipt.objects.create', side_effect=retryable_database_error()):
            self.post(self.base+'actions/', body, status=503)
        self.assertIsNone(self.target(self.b).confirmed_at)
        self.assertTrue(Membership.objects.get(event=self.event,user=self.b).attendance_review_required)
        self.assertFalse(Receipt.objects.filter(request_id=body['request_id']).exists())
        self.post(self.base+'actions/', body)

    def test_failed_exclusion_receipt_preserves_review_and_roster_history(self):
        self.approve(); self.create()
        before = RosterChange.objects.count()
        with patch('gatherings.roster.Receipt.objects.create', side_effect=retryable_database_error()):
            self.roster('set_attendance', target_id=str(self.target(self.b).pk), disposition='departed', status=503)
        m=Membership.objects.get(event=self.event,user=self.b)
        self.assertTrue(m.attendance_review_required); self.assertEqual(m.disposition,'expected')
        self.assertEqual(self.target(self.b).disposition,'expected')
        self.assertEqual(RosterChange.objects.count(),before)

    def test_failed_reapproval_restores_inactive_departure_and_all_old_evidence(self):
        m=self.add_legacy_b(); self.create(); self.confirm()
        self.roster('set_attendance',target_id=str(self.target(self.b).pk),disposition='departed')
        m.refresh_from_db(); m.active=False; m.save(update_fields=['active'])
        pending=self.pending_approval()
        old_members=list(Membership.objects.filter(pk=m.pk).values())
        old_targets=list(self.round.targets.values())
        old_receipts=list(EnrollmentReceipt.objects.values())
        with patch('enrollment.services.record',side_effect=retryable_database_error()):
            self.post(pending['url'],pending['body'],status=503)
        self.assertEqual(list(Membership.objects.filter(pk=m.pk).values()),old_members)
        self.assertEqual(list(self.round.targets.values()),old_targets)
        self.assertEqual(list(EnrollmentReceipt.objects.values()),old_receipts)
        self.post(pending['url'],pending['body'])

    def test_after_activity_started_new_approval_blocks_end_until_next_gathering(self):
        self.create(); self.confirm(); self.complete(); started=self.act('start',preparation_confirmed=True)
        original=EventState.objects.get(event=self.event).activity_started_at
        self.approve()
        self.act('end_event', verified=True, status=409)
        self.assertEqual(EventState.objects.get(event=self.event).activity_started_at,original)
        self.create(); self.confirm(); self.confirm(self.b); self.complete()
        self.act('end_event',verified=True)
        self.assertIsNotNone(EventState.objects.get(event=self.event).ended_at)
        # Closure does not retroactively revise an already committed start.
        self.assertEqual(Receipt.objects.get(request_id=started['request_id']).result['action'],'start')

    def test_closed_round_future_correction_does_not_clear_reapproval_review(self):
        m=self.add_legacy_b(); self.create(); self.confirm(); self.confirm(self.b); self.complete()
        m.active=False; m.save(update_fields=['active']); self.approve()
        self.roster('correct_closed', target_id=str(self.target(self.b).pk), disposition='absent', apply_future=True)
        self.assertTrue(Membership.objects.get(event=self.event,user=self.b).attendance_review_required)
        self.create(); self.confirm()
        self.complete(status=409)
        self.roster('set_attendance',target_id=str(self.target(self.b).pk),disposition='absent')
        self.complete(); self.act('start',preparation_confirmed=True)

    def test_operator_reactivation_uses_same_review_policy_and_replay_is_read_only(self):
        m=self.add_legacy_b(); m.active=False; m.disposition='departed'; m.save()
        opts={'event':str(self.event.pk),'owner':self.teacher.username,'username':self.b.username,
              'display_name':'Synthetic B','reason':'Verified rejoin','request_id':str(uuid.uuid4()),'role':'student'}
        call_command('set_gather_member',**opts,stdout=io.StringIO())
        m.refresh_from_db(); self.assertEqual(m.disposition,'expected'); self.assertTrue(m.attendance_review_required)
        self.create(); self.confirm(self.b)
        call_command('set_gather_member',**opts,stdout=io.StringIO())
        m.refresh_from_db(); self.assertFalse(m.attendance_review_required)


@skipUnless(connection.vendor=='postgresql','Real PostgreSQL required')
class ParticipationConcurrencyTests(ParticipationHelpers, TransactionTestCase):
    def race(self, jobs):
        barrier=threading.Barrier(len(jobs))
        def run(job):
            connections.close_all()
            try:
                c=APIClient(); c.raise_request_exception=False
                c.force_authenticate(get_user_model().objects.get(pk=self.teacher.pk))
                barrier.wait(10)
                response=c.post(job[0],copy.deepcopy(job[1]),format='json')
                return response.status_code,response.data
            finally:connections.close_all()
        with ThreadPoolExecutor(len(jobs)) as pool:return list(pool.map(run,jobs))

    def test_same_reconfirmation_uuid_commits_once(self):
        self.approve(); self.create()
        body=self.body('confirm',round_id=str(self.round.pk),target_id=str(self.target(self.b).pk))
        results=self.race([(self.base+'actions/',body)]*2)
        self.assertEqual([r[0] for r in results],[200,200],results)
        self.assertEqual(sum(r[1]['replayed'] for r in results),1)
        self.assertEqual(Receipt.objects.filter(event=self.event,request_id=body['request_id']).count(),1)
        self.assertFalse(Membership.objects.get(event=self.event,user=self.b).attendance_review_required)

    def test_confirmation_vs_explicit_exclusion_has_one_revision_winner(self):
        self.approve(); self.create()
        confirm=self.body('confirm',round_id=str(self.round.pk),target_id=str(self.target(self.b).pk))
        exclude=self.body('set_attendance',round_id=str(self.round.pk),target_id=str(self.target(self.b).pk),
                          disposition='absent',verified=True,reason='Synthetic verification')
        results=self.race([(self.base+'actions/',confirm),(self.base+'roster/actions/',exclude)])
        self.assertEqual(sorted(r[0] for r in results),[200,409],results)
        target=self.target(self.b)
        self.assertFalse(Membership.objects.get(event=self.event,user=self.b).attendance_review_required)
        self.assertEqual(target.disposition=='expected',bool(target.confirmed_at))
        self.assertEqual(Receipt.objects.filter(event=self.event,request_id__in=[confirm['request_id'],exclude['request_id']]).count(),1)

    def test_approval_vs_start_serializes_without_starting_with_preexisting_unreviewed_joiner(self):
        self.create(); self.confirm(); self.complete()
        pending=self.pending_approval()
        start=self.body('start',preparation_confirmed=True)
        results=self.race([(pending['url'],pending['body']),(self.base+'actions/',start)])
        self.assertEqual(results[0][0],200,results)
        self.assertIn(results[1][0],(200,409),results)
        if results[1][0]==200:
            # This start linearized before approval; the new approval then forces
            # a new final gathering. It must never masquerade as pre-start attendance.
            self.assertLess(results[1][1]['revision'],results[0][1]['receipt']['event_revision'])
            self.act('end_event',verified=True,status=409)
        else:
            self.assertIsNone(EventState.objects.get(event=self.event).activity_started_at)
            self.assertEqual(self.act('start',preparation_confirmed=True,status=409)['code'],'roster_mismatch')
        self.assertTrue(Membership.objects.get(event=self.event,user=self.b).attendance_review_required)

    def test_approval_vs_completion_cannot_leave_start_permitted(self):
        self.create(); self.confirm(); pending=self.pending_approval()
        complete=self.body('complete',round_id=str(self.round.pk))
        results=self.race([(pending['url'],pending['body']),(self.base+'actions/',complete)])
        self.assertEqual(results[0][0],200,results)
        self.assertIn(results[1][0],(200,409),results)
        self.assertFalse(self.state()['round']['can_complete'])
        self.act('start',preparation_confirmed=True,status=409)
        if results[1][0]==200:
            self.assertLess(results[1][1]['revision'],results[0][1]['receipt']['event_revision'])
        else:
            self.assertEqual(self.complete(status=409)['code'],'roster_mismatch')
