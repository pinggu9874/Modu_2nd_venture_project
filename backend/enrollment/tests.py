from config.testing import retryable_database_error
import uuid
from datetime import timedelta
from unittest.mock import patch
from django.contrib.auth import get_user_model
from django.db import IntegrityError,OperationalError,transaction
from django.test import TestCase,override_settings
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event
from gatherings.models import Membership,EventState,Round,Target
from .models import Invitation,EnrollmentReceipt
from .services import token_for

class EnrollmentTests(TestCase):
    def setUp(self):
        U=get_user_model();self.t=U.objects.create_user('teacher');self.s=U.objects.create_user('student');self.other=U.objects.create_user('other');self.a=U.objects.create_user('assistant');self.staff=U.objects.create_user('staff',is_staff=True)
        self.e=Event.objects.create(owner=self.t,name='Synthetic trip');self.grant=Membership.objects.create(event=self.e,user=self.a,role='teacher',display_name='Assistant')
        self.c=APIClient();self.base=f'/api/enrollment/events/{self.e.pk}/';self.gather=f'/api/gather/events/{self.e.pk}/'
    def req(self,path,data=None,actor=None,status=200):
        self.c.force_authenticate(actor or self.t)
        r=self.c.get(path) if data is None else self.c.post(path,data,format='json')
        self.assertEqual(r.status_code,status,r.data);return r.data
    def rev(self):
        row=EventState.objects.filter(event=self.e).first();return row.revision if row else 0
    def issue(self,**kw):
        status=kw.pop('status',200);actor=kw.pop('actor',self.t)
        body={'request_id':str(uuid.uuid4()),'username':self.s.username,'display_name':'Student A','ttl_minutes':15,'expected_event_revision':self.rev(),**kw}
        self.issue_body=body.copy();d=self.req(self.base+'invitations/',body,actor,status)
        if status==200:self.inv=d['invitation'];self.token=d['token']
        return d
    def claim(self,**kw):
        status=kw.pop('status',200);actor=kw.pop('actor',self.s)
        b={'request_id':str(uuid.uuid4()),'token':self.token,**kw};self.claim_body=b.copy()
        d=self.req('/api/enrollment/claim/',b,actor,status)
        if status==200:self.inv=d['invitation']
        return d
    def decision(self,action='approve',**kw):
        status=kw.pop('status',200);actor=kw.pop('actor',self.t)
        b={'request_id':str(uuid.uuid4()),'action':action,'expected_revision':self.inv['revision'],**({'physical_confirmed':True} if action=='approve' else {'reason':'Synthetic reason'}),**kw}
        self.decision_body=b.copy();self.decision_url=self.base+'invitations/'+self.inv['id']+'/decision/'
        d=self.req(self.decision_url,b,actor,status)
        if status==200:self.inv=d['invitation']
        return d
    def pending(self):self.issue();self.claim()
    def expire(self):Invitation.objects.filter(pk=self.inv['id']).update(expires_at=timezone.now()-timedelta(seconds=1))
    def test_anonymous_denied(self):
        self.c.force_authenticate(None);self.assertEqual(self.c.get('/api/enrollment/mine/').status_code,403)
    def test_student_and_staff_cannot_issue(self):
        self.issue(actor=self.s,status=404);self.issue(actor=self.staff,status=404)
    def test_only_assigned_teachers_list_event(self):
        self.assertEqual(len(self.req('/api/enrollment/events/',actor=self.a)['results']),1)
        self.assertEqual(self.req('/api/enrollment/events/',actor=self.staff)['results'],[])
    def test_inactive_teacher_denied(self):
        self.a.is_active=False;self.a.save();self.issue(actor=self.a,status=404)
    def test_account_bound_wrong_account_denied(self):
        self.issue();d=self.claim(actor=self.other,status=404);self.assertNotIn('Student',str(d));self.assertFalse(Membership.objects.filter(user=self.s).exists())
    def test_token_tampering_denied(self):
        self.issue();self.claim(token=self.token[:-1]+('A' if self.token[-1]!='A' else 'B'),status=404)
    def test_invalid_token_forms(self):
        self.issue()
        for token in ['garbage','SSJOIN1:'+'-'*36+':'+'A'*43,'SSJOIN1:'+str(uuid.uuid4())+':'+'A'*43]:self.claim(token=token,status=404)
    def test_no_token_in_lists_or_database_receipt(self):
        self.pending();text=str(self.req(self.base+'invitations/'))+str(self.req(self.base+'audit/'))+str(list(EnrollmentReceipt.objects.values()))
        self.assertNotIn(self.token,text);self.assertNotIn('token_hash',str(self.req(self.base+'invitations/')))
    def test_issued_not_listed_to_student_without_claim(self):
        self.issue();self.assertEqual(self.req('/api/enrollment/mine/',actor=self.s)['results'],[])
    def test_mine_isolated_from_other_students(self):
        self.pending();self.assertEqual(len(self.req('/api/enrollment/mine/',actor=self.s)['results']),1);self.assertEqual(self.req('/api/enrollment/mine/',actor=self.other)['results'],[])
    def test_claim_does_not_grant_membership(self):
        self.pending();self.assertFalse(Membership.objects.filter(user=self.s).exists());self.req(self.gather,actor=self.s,status=404)
    def test_approval_grants_membership_not_attendance(self):
        self.pending();self.decision();m=Membership.objects.get(user=self.s,event=self.e);self.assertTrue(m.active);self.assertEqual(str(m.join_invitation_id),self.inv['id']);self.assertEqual(Target.objects.count(),0);self.assertIsNone(EventState.objects.get(event=self.e).activity_started_at);self.assertEqual(self.req(self.gather,actor=self.s)['role'],'student')
    def test_approval_requires_in_person_confirmation(self):
        self.pending();self.decision(physical_confirmed=False,status=400);self.decision(physical_confirmed=1,status=400)
    def test_issue_cannot_approve_without_student_claim(self):self.issue();self.decision(status=409)
    def test_student_cannot_self_approve(self):self.pending();self.decision(actor=self.s,status=404)
    def test_issue_replay_same_token_one_invitation(self):
        d=self.issue();r=self.req(self.base+'invitations/',self.issue_body.copy());self.assertEqual(d['token'],r['token']);self.assertTrue(r['receipt']['replayed']);self.assertEqual(Invitation.objects.count(),1)
    def test_issue_replay_after_claim_hides_token(self):
        self.pending();r=self.req(self.base+'invitations/',self.issue_body.copy());self.assertIsNone(r['token']);self.assertEqual(r['invitation']['status'],'pending')
    def test_claim_replay_one_receipt(self):
        self.pending();r=self.req('/api/enrollment/claim/',self.claim_body.copy(),self.s);self.assertTrue(r['receipt']['replayed']);self.assertEqual(EnrollmentReceipt.objects.filter(actor=self.s).count(),1)
    def test_second_claim_new_id_rejected(self):self.pending();self.claim(status=409)
    def test_approve_repeat_same_id_and_new_id(self):
        self.pending();self.decision();b=self.decision_body.copy();url=self.decision_url;r=self.req(url,b);self.assertTrue(r['receipt']['replayed']);self.decision(status=409);self.assertEqual(Membership.objects.filter(user=self.s).count(),1)
    def test_old_approve_receipt_returns_current_revoked_state(self):
        self.pending();self.decision();b=self.decision_body.copy();url=self.decision_url;self.decision('revoke');r=self.req(url,b);self.assertEqual(r['invitation']['status'],'revoked');self.assertFalse(r['invitation']['membership_active'])
    def test_request_id_reuse_different_payload_rejected(self):
        self.issue();self.req(self.base+'invitations/',{**self.issue_body,'display_name':'Other'},status=409)
    def test_request_id_reuse_other_event_rejected(self):
        self.issue();e=Event.objects.create(owner=self.t,name='Other event');self.req(f'/api/enrollment/events/{e.pk}/invitations/',{**self.issue_body,'expected_event_revision':0},status=409)
    def test_expired_claim_rejected(self):self.issue();self.expire();self.claim(status=409)
    def test_expired_pending_cannot_approve(self):self.pending();self.expire();self.decision(status=409);self.assertFalse(Membership.objects.filter(user=self.s).exists())
    def test_expiry_boundary_inclusive(self):
        self.issue();now=timezone.now();Invitation.objects.filter(pk=self.inv['id']).update(expires_at=now)
        with patch('enrollment.services.timezone.now',return_value=now):self.claim(status=409)
    def test_approved_membership_does_not_expire(self):
        self.pending();self.decision();self.expire();self.assertEqual(self.req('/api/enrollment/mine/',actor=self.s)['results'][0]['status'],'approved');self.req(self.gather,actor=self.s)
    def test_reissue_revokes_old_and_uses_new_token(self):
        self.issue();old=self.token;r=self.decision('reissue');self.assertNotEqual(old,r['token']);self.claim(token=old,status=409);self.token=r['token'];self.claim();self.assertEqual(Invitation.objects.count(),2)
    def test_reissue_replay_no_third_invitation(self):
        self.issue();d=self.decision('reissue');r=self.req(self.decision_url,self.decision_body.copy());self.assertEqual(d['token'],r['token']);self.assertEqual(Invitation.objects.count(),2)
    def test_reject_requires_reason_and_blocks_reuse(self):
        self.pending();self.decision('reject',reason=' ',status=400);self.decision('reject');self.claim(status=409)
    def test_revoke_removes_grant_and_old_claim_replay_denied(self):
        self.pending();b=self.claim_body.copy();self.decision();self.decision('revoke');self.req('/api/enrollment/claim/',b,self.s,409);self.req(self.gather,actor=self.s,status=404)
    def test_revoke_old_invitation_does_not_remove_manual_grant(self):
        self.pending();self.decision();Membership.objects.filter(user=self.s).update(join_invitation_id=None);self.decision('revoke');self.assertTrue(Membership.objects.get(user=self.s).active)
    def test_inactive_target_approval_denied(self):self.pending();self.s.is_active=False;self.s.save();self.decision(status=409)
    def test_staff_target_and_unknown_account_not_issuable(self):
        self.issue(username='missing',status=400);self.issue(username=self.staff.username,status=400);self.issue(username=self.t.username,status=400)
    def test_existing_member_not_overwritten(self):
        Membership.objects.create(event=self.e,user=self.s,role='student',display_name='Existing');self.issue(status=409)
    def test_duplicate_live_invite_prevented(self):self.issue();self.issue(status=409);self.assertEqual(Invitation.objects.count(),1)
    def test_stale_revision_cannot_approve(self):self.pending();self.decision(expected_revision=1,status=409)
    def test_revoked_teacher_cannot_replay_approval(self):
        self.pending();self.decision(actor=self.a);b=self.decision_body.copy();self.grant.active=False;self.grant.save();self.req(self.decision_url,b,self.a,404)
    def test_wrong_event_invitation_denied(self):
        self.pending();e=Event.objects.create(owner=self.t,name='Other');self.req(f'/api/enrollment/events/{e.pk}/invitations/{self.inv["id"]}/decision/',{'request_id':str(uuid.uuid4()),'action':'approve','expected_revision':2,'physical_confirmed':True},status=404)
    def test_strict_validation_and_ttl(self):
        for ttl in [True,0,61,'15']:self.issue(ttl_minutes=ttl,status=400)
        self.issue(role='teacher',status=400);self.issue(display_name=' ',status=400);self.issue(expected_event_revision=True,status=400)
    def test_transaction_rollback_on_receipt_failure(self):
        self.pending()
        with patch('enrollment.services.record',side_effect=retryable_database_error()):self.decision(status=503)
        self.assertFalse(Membership.objects.filter(user=self.s).exists());self.assertEqual(Invitation.objects.get(pk=self.inv['id']).status,'pending')
    def test_cross_event_unique_receipt_race_is_controlled(self):
        self.issue()
        with patch('enrollment.services.existing',return_value=None):
            e=Event.objects.create(owner=self.t,name='Second');self.req(f'/api/enrollment/events/{e.pk}/invitations/',{**self.issue_body,'expected_event_revision':0},status=409)
        self.assertEqual(Invitation.objects.count(),1)
    def test_secret_rotation_invalidates_unclaimed_token(self):
        self.issue()
        with override_settings(SECRET_KEY='rotated-test-key'):self.claim(status=404)
    def test_new_approval_does_not_mutate_open_round_roster(self):
        Membership.objects.create(event=self.e,user=self.other,role='student',display_name='Other')
        d=self.req(self.gather+'actions/',{'action':'create','request_id':str(uuid.uuid4()),'expected_revision':0,'place':'Gate','instruction':'Meet'})
        self.pending();self.decision();self.assertEqual(Target.objects.filter(round_id=d['round_id']).count(),1);self.assertIsNone(self.req(self.gather,actor=self.s)['round'])
    def test_cache_control_private_responses(self):
        self.c.force_authenticate(self.s);r=self.c.get('/api/enrollment/mine/');self.assertIn('no-store',r['Cache-Control'])
    def test_historical_reissues_do_not_bury_pending_student(self):
        self.pending()
        Invitation.objects.bulk_create([Invitation(event=self.e,target=self.s,issuer=self.t,display_name='Old',token_hash='old',expires_at=timezone.now(),status='revoked') for _ in range(101)])
        d=self.req(self.base+'invitations/');self.assertTrue(d['truncated']);self.assertEqual(len(d['results']),100);self.assertEqual(d['results'][0]['id'],self.inv['id'])
