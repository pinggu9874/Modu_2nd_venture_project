from config.testing import retryable_database_error
import uuid
from unittest.mock import patch
from django.contrib.auth import get_user_model
from django.db import IntegrityError, OperationalError, transaction
from django.test import TestCase
from rest_framework.test import APIClient
from observations.models import Event
from .models import Membership,Round,Target,Receipt,EventState,RosterChange

class RosterTests(TestCase):
    def setUp(self):
        U=get_user_model();self.teacher=U.objects.create_user('teacher');self.student=U.objects.create_user('student');self.other=U.objects.create_user('outsider',is_staff=True)
        self.e=Event.objects.create(owner=self.teacher,name='Synthetic');self.m=Membership.objects.create(event=self.e,user=self.student,role='student',display_name='Student')
        self.c=APIClient();self.c.force_authenticate(self.teacher);self.base=f'/api/gather/events/{self.e.pk}/'
        self.r=self.gather('create',place='Gate',instruction='Meet')['round_id'];self.t=Target.objects.get(round_id=self.r)
    def revision(self):return EventState.objects.get(event=self.e).revision
    def gather(self,action,status=200,**kw):
        d={'action':action,'request_id':str(uuid.uuid4()),'expected_revision':self.revision() if EventState.objects.filter(event=self.e).exists() else 0,**kw}
        r=self.c.post(self.base+'actions/',d,format='json');self.assertEqual(r.status_code,status,r.data);return r.data
    def edit(self,action='set_attendance',status=200,**kw):
        d={'action':action,'request_id':str(uuid.uuid4()),'expected_revision':self.revision(),'round_id':self.r,'reason':'Teacher verified facts','verified':True,**({'target_id':str(self.t.pk),'disposition':'absent'} if action in ('set_attendance','correct_closed') else {}),**kw}
        r=self.c.post(self.base+'roster/actions/',d,format='json');self.assertEqual(r.status_code,status,r.data);return r.data
    def state(self):return self.c.get(self.base).data
    def complete(self):
        self.gather('confirm',round_id=self.r,target_id=str(self.t.pk));self.gather('complete',round_id=self.r)
    def test_absent_not_present(self):
        self.edit();s=self.state()['round'];self.assertEqual(s['counts']['absent'],1);self.assertEqual(s['counts']['confirmed'],0);self.assertFalse(s['can_complete'])
    def test_all_excluded_cannot_complete(self):
        self.edit();self.gather('complete',round_id=self.r,status=409)
    def test_late_still_required(self):
        self.edit(disposition='late');self.assertEqual(self.state()['round']['counts']['required'],1);self.gather('complete',round_id=self.r,status=409);self.complete()
    def test_departed_clears_physical(self):
        self.gather('confirm',round_id=self.r,target_id=str(self.t.pk));self.edit(disposition='departed');self.t.refresh_from_db();self.assertIsNone(self.t.confirmed_at)
    def test_excluded_confirmation_rejected(self):
        self.edit();self.gather('confirm',round_id=self.r,target_id=str(self.t.pk),status=409)
    def test_return_requires_new_confirmation(self):
        self.edit();self.edit(disposition='expected');self.assertFalse(self.state()['round']['can_complete'])
    def test_future_round_inherits_status_not_confirmation(self):
        self.edit(disposition='late');self.complete();r=self.gather('create',place='Next',instruction='Meet')['round_id'];t=Target.objects.get(round_id=r);self.assertEqual(t.disposition,'late');self.assertIsNone(t.confirmed_at)
    def test_replay_one_change(self):
        key=str(uuid.uuid4());rev=self.revision();a=self.edit(request_id=key);b=self.edit(request_id=key,expected_revision=rev);self.assertTrue(b['replayed']);self.assertEqual(a['change_id'],b['change_id']);self.assertEqual(RosterChange.objects.count(),1)
    def test_key_reuse_rejected(self):
        key=str(uuid.uuid4());self.edit(request_id=key);self.edit(request_id=key,disposition='late',status=409)
    def test_stale_revision_zero_write(self):
        self.edit(expected_revision=0,status=409);self.assertEqual(RosterChange.objects.count(),0)
    def test_semantic_duplicate(self):
        self.edit();self.edit(status=409);self.assertEqual(RosterChange.objects.count(),1)
    def test_students_cannot_edit(self):
        self.c.force_authenticate(self.student);self.edit(status=404)
    def test_staff_not_teacher(self):
        self.c.force_authenticate(self.other);self.edit(status=404)
    def test_anonymous(self):
        self.c.force_authenticate(None);self.edit(status=403)
    def test_revoked_teacher_cannot_replay(self):
        key=str(uuid.uuid4());self.edit(request_id=key);self.teacher.is_active=False;self.teacher.save();self.edit(request_id=key,status=404)
    def test_strict_inputs(self):
        for kw in [{'verified':False},{'reason':' '},{'reason':'x'*301},{'expected_revision':True},{'target_id':'bad'},{'action':[]},{'disposition':[]},{'x':1},{'round_id':None}]:
            with self.subTest(kw=kw):self.edit(status=400,**kw)
    def test_wrong_target(self):self.edit(target_id=str(uuid.uuid4()),status=404)
    def test_wrong_round(self):self.edit(round_id=str(uuid.uuid4()),status=404)
    def test_open_help_blocks_exclusion(self):
        self.c.force_authenticate(self.student);self.gather('help',round_id=self.r);self.c.force_authenticate(self.teacher);self.edit(status=409)
    def test_help_after_exclusion_blocks_completion(self):
        self.edit();self.c.force_authenticate(self.student);self.gather('help',round_id=self.r);self.c.force_authenticate(self.teacher);self.assertEqual(self.state()['round']['counts']['unresolved_help'],1)
    def new_member(self):
        u=get_user_model().objects.create_user('late');return Membership.objects.create(event=self.e,user=u,role='student',display_name='Late')
    def test_include_explicit_approved_member(self):
        m=self.new_member();self.assertEqual(Target.objects.count(),1);self.edit('include_member',member_id=m.pk);t=Target.objects.get(member=m);self.assertIsNone(t.confirmed_at);self.assertIsNone(t.acknowledged_at)
    def test_include_denies_inactive(self):
        m=self.new_member();m.active=False;m.save();self.edit('include_member',member_id=m.pk,status=404)
    def test_include_denies_teacher_and_foreign(self):
        a=Membership.objects.create(event=self.e,user=self.other,role='teacher',display_name='Other');self.edit('include_member',member_id=a.pk,status=404)
    def test_include_duplicate(self):self.edit('include_member',member_id=self.m.pk,status=409)
    def test_undo_preserves_history(self):
        a=self.edit();self.edit('undo_change',change_id=a['change_id']);self.t.refresh_from_db();self.assertEqual(self.t.disposition,'expected');self.assertEqual(RosterChange.objects.count(),2)
    def test_undo_never_restores_confirmation(self):
        self.gather('confirm',round_id=self.r,target_id=str(self.t.pk));a=self.edit();self.edit('undo_change',change_id=a['change_id']);self.t.refresh_from_db();self.assertIsNone(self.t.confirmed_at)
    def test_undo_duplicate(self):
        a=self.edit();self.edit('undo_change',change_id=a['change_id']);self.edit('undo_change',change_id=a['change_id'],status=409)
    def test_undo_cannot_undo_undo(self):
        a=self.edit();b=self.edit('undo_change',change_id=a['change_id']);self.edit('undo_change',change_id=b['change_id'],status=409)
    def test_undo_followup_prevents_lost_change(self):
        a=self.edit();self.edit(disposition='late');self.edit('undo_change',change_id=a['change_id'],status=409)
    def test_undo_after_ack_rejected(self):
        a=self.edit();self.c.force_authenticate(self.student);self.gather('ack',round_id=self.r);self.c.force_authenticate(self.teacher);self.edit('undo_change',change_id=a['change_id'],status=409)
    def test_undo_include_tombstone_reinclude(self):
        m=self.new_member();a=self.edit('include_member',member_id=m.pk);self.edit('undo_change',change_id=a['change_id']);self.assertEqual(Target.objects.get(member=m).disposition,'removed');self.edit('include_member',member_id=m.pk);self.assertEqual(Target.objects.filter(member=m).count(),1)
    def test_completed_original_immutable(self):
        self.complete();before=self.state()['round']['completion_snapshot'];self.edit('correct_closed',apply_future=False);self.assertEqual(self.state()['round']['completion_snapshot'],before);self.t.refresh_from_db();self.assertEqual(self.t.disposition,'expected');self.assertTrue(self.state()['round']['review_required'])
    def test_completed_plain_edit_rejected(self):
        self.complete();self.edit(status=409)
    def test_closed_correction_requires_completed(self):self.edit('correct_closed',apply_future=False,status=409)
    def test_closed_blocks_start(self):
        self.complete();self.edit('correct_closed',apply_future=False);self.gather('start',preparation_confirmed=True,status=409)
    def test_new_recheck_can_start(self):
        self.complete();self.edit('correct_closed',apply_future=False);self.r=self.gather('create',place='Recheck',instruction='Meet')['round_id'];self.t=Target.objects.get(round_id=self.r);self.complete();self.gather('start',preparation_confirmed=True)
    def test_closed_future_explicit(self):
        self.complete();self.edit('correct_closed',apply_future=True);self.m.refresh_from_db();self.assertEqual(self.m.disposition,'absent')
    def test_old_round_cannot_change_future(self):
        self.complete();self.gather('create',place='Next',instruction='Meet');self.edit('correct_closed',apply_future=True,status=409);self.edit('correct_closed',apply_future=False)
    def test_closed_undo_does_not_remove_review_flag(self):
        self.complete();a=self.edit('correct_closed',apply_future=True);self.edit('undo_change',change_id=a['change_id']);self.m.refresh_from_db();self.assertEqual(self.m.disposition,'expected');self.assertTrue(self.state()['round']['review_required'])
    def test_started_timestamp_preserved(self):
        self.complete();self.gather('start',preparation_confirmed=True);before=self.state()['activity_started_at'];self.edit('correct_closed',apply_future=False);self.assertEqual(before,self.state()['activity_started_at'])
    def test_student_only_own_history(self):
        m=self.new_member();self.edit('include_member',member_id=m.pk);self.edit();self.c.force_authenticate(self.student);s=self.state();self.assertEqual(len(s['roster_changes']['results']),1);self.assertNotIn('eligible_members',s);self.assertNotIn('completion_snapshot',s['round']);self.assertNotIn('actor',s['roster_changes']['results'][0])
    def test_receipt_failure_atomic_rollback(self):
        v=self.revision()
        with patch('gatherings.roster.Receipt.objects.create',side_effect=RuntimeError('fault')):
            with self.assertRaises(RuntimeError):self.edit()
        self.t.refresh_from_db();self.assertEqual(self.t.disposition,'expected');self.assertEqual(self.revision(),v);self.assertEqual(RosterChange.objects.count(),0)
    def test_busy_503_no_commit(self):
        with patch('gatherings.roster.command',side_effect=retryable_database_error()):self.edit(status=503)
        self.assertEqual(RosterChange.objects.count(),0)
    def test_db_constraints(self):
        with self.assertRaises(IntegrityError),transaction.atomic():Target.objects.filter(pk=self.t.pk).update(disposition='bogus')
        with self.assertRaises(IntegrityError),transaction.atomic():Membership.objects.filter(pk=self.m.pk).update(disposition='removed')
    def test_closed_multiple_corrections_undo_restores_previous_note(self):
        self.complete();self.edit('correct_closed',disposition='absent',apply_future=False)
        b=self.edit('correct_closed',disposition='late',apply_future=False)
        c=self.edit('undo_change',change_id=b['change_id'])
        self.assertEqual(RosterChange.objects.get(pk=c['change_id']).after['correction_disposition'],'absent')
