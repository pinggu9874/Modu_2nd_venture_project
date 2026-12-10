import copy,uuid
from django.contrib.auth import get_user_model
from django.test import TestCase
from rest_framework.test import APIClient
from observations.models import Event
from .models import EventState,Membership,Round,Receipt
from .services import command,validate

class ClosureTests(TestCase):
    def setUp(self):
        U=get_user_model();self.teacher=U.objects.create_user('teacher');self.student=U.objects.create_user('student');self.other=U.objects.create_user('other')
        self.e=Event.objects.create(owner=self.teacher,name='Closure');self.m=Membership.objects.create(event=self.e,user=self.student,role='student',display_name='A')
        self.c=APIClient();self.c.force_authenticate(self.teacher);self.url=f'/api/gather/events/{self.e.pk}/'
    def body(self,action,**kw):
        s=EventState.objects.filter(event=self.e).first()
        return dict(action=action,request_id=str(uuid.uuid4()),expected_revision=s.revision if s else 0,**kw)
    def post(self,b):return self.c.post(self.url+'actions/',b,format='json')
    def ready(self):
        rid=self.post(self.body('create',place='Gate',instruction='Meet')).data['round_id'];self.r=Round.objects.get(pk=rid);self.t=self.r.targets.get()
        self.post(self.body('confirm',round_id=rid,target_id=str(self.t.pk)))
        self.post(self.body('complete',round_id=rid));self.post(self.body('start',preparation_confirmed=True))
    def end(self):return self.post(self.body('end_event',verified=True))
    def test_close_snapshot_and_no_duplicate(self):
        self.ready();b=self.body('end_event',verified=True);a=self.post(b);self.assertEqual(a.status_code,200)
        self.assertTrue(self.post(b).data['replayed']);self.assertEqual(self.end().status_code,409)
        self.assertEqual(Receipt.objects.filter(command__action='end_event').count(),1)
        s=self.c.get(self.url).data;self.assertEqual(s['closure']['original']['ended_by'],self.teacher.pk);self.assertFalse(s['closure']['device_shutdown_verified'])
    def test_not_started_and_unverified(self):
        self.assertEqual(self.end().status_code,409);self.assertEqual(self.post(self.body('end_event',verified=False)).status_code,400)
    def test_open_round_blocks(self):
        self.ready();self.post(self.body('create',place='Back',instruction='Meet'));self.assertEqual(self.end().data['code'],'round_open')
    def test_help_blocks_even_completed(self):
        self.ready();self.t.help_open=True;self.t.save();self.assertEqual(self.end().data['code'],'unresolved_help')
    def test_mismatch_and_new_member_block(self):
        self.ready();Membership.objects.create(event=self.e,user=self.other,role='student',display_name='B');self.assertEqual(self.end().data['code'],'roster_mismatch')
    def test_review_blocks(self):
        self.ready();self.r.refresh_from_db();self.r.review_required=True;self.r.save(update_fields=['review_required']);self.assertEqual(self.end().data['code'],'recheck_required')
    def test_student_and_other_cannot_close(self):
        self.ready()
        for u in (self.student,self.other):
            self.c.force_authenticate(u);self.assertEqual(self.end().status_code,404)
    def test_student_sees_closed_without_class_summary(self):
        self.ready();self.end();self.c.force_authenticate(self.student);d=self.c.get(self.url).data;self.assertTrue(d['ended_at']);self.assertNotIn('closure',d)
    def test_late_mutations_rejected(self):
        self.ready();late=self.body('create',place='Late',instruction='Late');self.end()
        for b in (late,self.body('create',place='New',instruction='New'),self.body('start',preparation_confirmed=True)):
            self.assertEqual(self.post(b).data['code'],'event_closed')
        self.c.force_authenticate(self.student)
        for action in ('ack','help'):self.assertEqual(self.post(self.body(action,round_id=str(self.r.pk))).data['code'],'event_closed')
    def test_lost_response_recovery(self):
        self.ready();b=self.body('end_event',verified=True);self.post(b)
        d=self.c.post(self.url+'recovery/',{'kind':'gather','command':b},format='json');self.assertEqual(d.data['state'],'committed');self.assertTrue(self.post(b).data['replayed'])
    def test_request_reuse_and_stale_close(self):
        self.ready();b=self.body('end_event',verified=True);self.post(b);b['expected_revision']+=1;self.assertEqual(self.post(b).data['code'],'request_reused')
    def test_correction_preserves_original_and_membership(self):
        self.ready();self.end();s=EventState.objects.get(event=self.e);original=copy.deepcopy(s.closure_snapshot)
        b=self.body('correct_event',member_id=self.m.pk,disposition='absent',reason='Verified correction',verified=True)
        self.assertEqual(self.post(b).status_code,200);self.assertTrue(self.post(b).data['replayed'])
        s.refresh_from_db();self.m.refresh_from_db();self.assertEqual(s.closure_snapshot,original);self.assertEqual(self.m.disposition,'expected')
        d=self.c.get(self.url).data['closure'];self.assertEqual(d['corrected_members'][0]['disposition'],'absent');self.assertEqual(d['corrections'][0]['before'],{'disposition':'expected'})
    def test_stale_correction_conflicts(self):
        self.ready();self.end();b=self.body('correct_event',member_id=self.m.pk,disposition='absent',reason='a',verified=True);late={**b,'request_id':str(uuid.uuid4()),'disposition':'departed'}
        self.post(b);self.assertEqual(self.post(late).data['code'],'revision_conflict')
    def test_correction_invalid_and_before_end(self):
        self.ready();b=self.body('correct_event',member_id=self.m.pk,disposition='absent',reason='a',verified=True);self.assertEqual(self.post(b).data['code'],'event_not_closed');self.end()
        for changes in ({'member_id':True},{'reason':' '},{'verified':False},{'disposition':'bad'}):self.assertEqual(self.post({**b,**changes}).status_code,400)
        self.assertEqual(self.post(self.body('correct_event',member_id=99999,disposition='absent',reason='a',verified=True)).status_code,409)
    def test_old_roster_correction_denied(self):
        self.ready();self.end();b=self.body('correct_closed',round_id=str(self.r.pk),target_id=str(self.t.pk),disposition='absent',apply_future=False,reason='a',verified=True)
        self.assertEqual(self.c.post(self.url+'roster/actions/',b,format='json').data['code'],'event_closed_use_correction')
    def test_invite_issue_after_end_denied(self):
        self.ready();self.end();b=dict(request_id=str(uuid.uuid4()),username='other',display_name='B',ttl_minutes=15,expected_event_revision=EventState.objects.get(event=self.e).revision)
        self.assertEqual(self.c.post(f'/api/enrollment/events/{self.e.pk}/invitations/',b,format='json').data['code'],'event_closed')
    def test_same_state_correction_denied(self):
        self.ready();self.end();self.assertEqual(self.post(self.body('correct_event',member_id=self.m.pk,disposition='expected',reason='a',verified=True)).data['code'],'already_recorded')
    def test_permission_revocation_blocks_replay(self):
        Membership.objects.create(event=self.e,user=self.other,role='teacher',display_name='T');self.ready();self.c.force_authenticate(self.other);b=self.body('end_event',verified=True);self.post(b)
        Membership.objects.filter(user=self.other).update(active=False);self.assertEqual(self.post(b).status_code,404)
    def test_pending_invite_claim_approve_reissue_and_revoke_after_close(self):
        from enrollment.services import issue,claim,decide,validate as jv
        self.ready()
        issued=issue(self.e.pk,self.teacher,jv(dict(request_id=str(uuid.uuid4()),username='other',display_name='B',ttl_minutes=15,expected_event_revision=EventState.objects.get(event=self.e).revision),'issue'))
        claim_body=dict(request_id=str(uuid.uuid4()),token=issued['token'])
        claimed=claim(self.other,jv(dict(claim_body),'claim'));self.assertEqual(self.end().status_code,200)
        self.c.force_authenticate(self.other)
        self.assertEqual(self.c.post('/api/enrollment/claim/',dict(request_id=str(uuid.uuid4()),token=issued['token']),format='json').data['code'],'event_closed')
        self.assertTrue(self.c.post('/api/enrollment/claim/',claim_body,format='json').data['receipt']['replayed'])
        self.c.force_authenticate(self.teacher);url=f"/api/enrollment/events/{self.e.pk}/invitations/{issued['invitation']['id']}/decision/"
        for action in ('approve','reissue','reject'):
            b=dict(request_id=str(uuid.uuid4()),action=action,expected_revision=claimed['invitation']['revision'],**({'physical_confirmed':True} if action=='approve' else {'reason':'test'}))
            self.assertEqual(self.c.post(url,b,format='json').data['code'],'event_closed')
        b=dict(request_id=str(uuid.uuid4()),action='revoke',expected_revision=claimed['invitation']['revision'],reason='security')
        self.assertEqual(self.c.post(url,b,format='json').status_code,200)
    def test_old_committed_action_replays_without_reopening(self):
        b=self.body('create',place='Gate',instruction='Meet');self.post(b);r=Round.objects.get(event=self.e)
        self.post(self.body('confirm',round_id=str(r.pk),target_id=str(r.targets.get().pk)));self.post(self.body('complete',round_id=str(r.pk)));self.post(self.body('start',preparation_confirmed=True));self.end()
        self.assertTrue(self.post(b).data['replayed']);self.assertEqual(Round.objects.filter(event=self.e).count(),1);self.assertTrue(EventState.objects.get(event=self.e).ended_at)
