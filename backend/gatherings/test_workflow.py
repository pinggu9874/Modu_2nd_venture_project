import uuid
from django.contrib.auth import get_user_model
from django.test import TestCase
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event
from .models import Membership, EventState, Round, Receipt, RosterChange
from .services import command, validate
from . import roster


class WorkflowTests(TestCase):
    def setUp(self):
        U=get_user_model();self.teacher=U.objects.create_user('teacher');self.student=U.objects.create_user('student');self.outsider=U.objects.create_user('outsider',is_staff=True)
        self.event=Event.objects.create(owner=self.teacher,name='Synthetic');self.member=Membership.objects.create(event=self.event,user=self.student,role='student',display_name='A')
        self.client=APIClient();self.client.force_authenticate(self.teacher);self.base=f'/api/gather/events/{self.event.pk}/'
    def body(self, action='create', **kw):
        st=EventState.objects.filter(event=self.event).first()
        return {'action':action,'request_id':str(uuid.uuid4()),'expected_revision':st.revision if st else 0,**({'place':'Gate','instruction':'Meet'} if action=='create' else {}),**kw}
    def send(self,body,actor=None):return command(self.event.pk,actor or self.teacher,validate(dict(body)))
    def recovery(self,body,kind='gather',**kw):return self.client.post(self.base+'recovery/',{'kind':kind,'command':body,**kw},format='json')
    def complete(self):
        rid=self.send(self.body())['round_id'];r=Round.objects.get(pk=rid);t=r.targets.get();self.send(self.body('confirm',round_id=rid,target_id=str(t.pk)));self.send(self.body('complete',round_id=rid));return r
    def test_receipt_lookup_does_not_apply_then_confirms(self):
        b=self.body();self.assertEqual(self.recovery(b).data['state'],'not_recorded');self.assertEqual(Round.objects.count(),0)
        self.send(b);d=self.recovery(b).data;self.assertEqual(d['state'],'committed');self.assertNotIn('command',d);self.assertEqual(Receipt.objects.count(),1)
    def test_digest_mismatch(self):
        b=self.body();self.send(b);b['place']='Changed';self.assertEqual(self.recovery(b).status_code,409)
    def test_actor_header_rejects_wrong_cookie_account_without_write(self):
        b=self.body();r=self.client.post(self.base+'actions/',b,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.student.pk));self.assertEqual(r.status_code,403);self.assertFalse(Receipt.objects.exists())
    def test_current_actor_header_works(self):
        self.assertEqual(self.client.post(self.base+'actions/',self.body(),format='json',HTTP_X_WORKFLOW_ACTOR=str(self.teacher.pk)).status_code,200)
    def test_student_cannot_read_teacher_receipt(self):
        b=self.body();self.send(b);self.client.force_authenticate(self.student);self.assertEqual(self.recovery(b).status_code,404)
    def test_student_own_receipt_and_revocation(self):
        rid=self.send(self.body())['round_id'];b=self.body('ack',round_id=rid);self.send(b,self.student);self.client.force_authenticate(self.student);self.assertEqual(self.recovery(b).data['state'],'committed')
        self.member.active=False;self.member.save();self.assertEqual(self.recovery(b).status_code,404)
    def test_other_teacher_receipt_not_leaked(self):
        b=self.body();self.send(b);Membership.objects.create(event=self.event,user=self.outsider,role='teacher',display_name='B');self.client.force_authenticate(self.outsider);self.assertEqual(self.recovery(b).data['state'],'not_recorded')
    def test_recovery_strict_fields(self):
        self.assertEqual(self.recovery(self.body(),secret='x').status_code,400)
        self.assertEqual(self.recovery(self.body(),kind='claim').status_code,400)
    def test_issue_receipt_redacts_token(self):
        from enrollment.services import issue,validate as jv
        b={'request_id':str(uuid.uuid4()),'username':self.outsider.username,'display_name':'B','ttl_minutes':15,'expected_event_revision':0}
        self.outsider.is_staff=False;self.outsider.save();issue(self.event.pk,self.teacher,jv(dict(b),'issue'))
        d=self.recovery(b,'enrollment_issue');self.assertEqual(d.status_code,200);self.assertEqual(d.data['state'],'committed');self.assertNotIn('token',str(d.data))
    def test_decision_receipt(self):
        from enrollment.services import issue,decide,validate as jv
        self.outsider.is_staff=False;self.outsider.save();b={'request_id':str(uuid.uuid4()),'username':self.outsider.username,'display_name':'B','ttl_minutes':15,'expected_event_revision':0}
        result=issue(self.event.pk,self.teacher,jv(b,'issue'));iid=result['invitation']['id']
        b={'request_id':str(uuid.uuid4()),'action':'revoke','expected_revision':1,'reason':'Changed'};decide(self.event.pk,iid,self.teacher,jv(dict(b),'decide'))
        self.assertEqual(self.recovery(b,'enrollment_decide',invitation_id=iid).data['state'],'committed')
    def test_revoke_blocks_complete_and_records_exclusion(self):
        rid=self.send(self.body())['round_id'];r=Round.objects.get(pk=rid);t=r.targets.get();self.send(self.body('confirm',round_id=rid,target_id=str(t.pk)))
        self.member.active=False;self.member.save();d=self.client.get(self.base).data;self.assertFalse(d['round']['can_complete']);self.assertEqual(len(d['roster_mismatch']['invalid_targets']),1)
        self.assertEqual(self.client.post(self.base+'actions/',self.body('complete',round_id=rid),format='json').status_code,409)
        b=self.body('exclude_inactive',round_id=rid,target_id=str(t.pk),verified=True,reason='Teacher verified departure')
        roster.command(self.event.pk,self.teacher,roster.validate(b));t.refresh_from_db();self.assertEqual(t.disposition,'removed');self.assertIsNone(t.confirmed_at);self.assertEqual(RosterChange.objects.count(),1)
    def test_disabled_user_and_role_change_detected(self):
        self.send(self.body());self.student.is_active=False;self.student.save();self.assertEqual(len(self.client.get(self.base).data['roster_mismatch']['invalid_targets']),1)
        self.student.is_active=True;self.student.save();self.member.role='teacher';self.member.save();self.assertEqual(len(self.client.get(self.base).data['roster_mismatch']['invalid_targets']),1)
    def test_valid_target_cannot_be_excluded_with_special_action(self):
        rid=self.send(self.body())['round_id'];t=Round.objects.get(pk=rid).targets.get();b=self.body('exclude_inactive',round_id=rid,target_id=str(t.pk),verified=True,reason='x')
        self.assertEqual(self.client.post(self.base+'roster/actions/',b,format='json').status_code,409)
    def test_help_prevents_inactive_exclusion(self):
        rid=self.send(self.body())['round_id'];t=Round.objects.get(pk=rid).targets.get();t.help_open=True;t.save();self.member.active=False;self.member.save()
        b=self.body('exclude_inactive',round_id=rid,target_id=str(t.pk),verified=True,reason='x');self.assertEqual(self.client.post(self.base+'roster/actions/',b,format='json').status_code,409)
    def test_closed_snapshot_preserved_and_start_blocked(self):
        r=self.complete();r.refresh_from_db();original=r.completion_snapshot;self.member.active=False;self.member.save()
        self.assertEqual(self.client.post(self.base+'actions/',self.body('start',preparation_confirmed=True),format='json').status_code,409)
        self.assertEqual(self.client.get(self.base+f'history/{r.pk}/').data['completion_snapshot'],original)
    def test_new_members_informational_only(self):
        self.send(self.body());Membership.objects.create(event=self.event,user=self.outsider,role='student',display_name='B')
        d=self.client.get(self.base).data;self.assertEqual(len(d['roster_mismatch']['not_in_round']),1);self.assertEqual(len(d['round']['targets']),1)
    def test_student_snapshot_no_mismatch_names(self):
        self.send(self.body());self.client.force_authenticate(self.student);self.assertNotIn('roster_mismatch',self.client.get(self.base).data)
    def test_history_teacher_only_cross_event_and_no_store(self):
        r=self.complete();response=self.client.get(self.base+'history/');self.assertEqual(response['Cache-Control'],'no-store')
        other=Event.objects.create(owner=self.teacher,name='Other');self.assertEqual(self.client.get(f'/api/gather/events/{other.pk}/history/{r.pk}/').status_code,404)
        for actor in (self.student,self.outsider):
            self.client.force_authenticate(actor)
            for path in ('history/',f'history/{r.pk}/','history/audit/'):
                self.assertEqual(self.client.get(self.base+path).status_code,404)
    def test_round_pagination_no_duplicate_after_new_insert(self):
        Round.objects.bulk_create([Round(event=self.event,created_by=self.teacher,number=i,status='cancelled',place='x',instruction='x') for i in range(1,24)])
        first=self.client.get(self.base+'history/').data;self.assertEqual(len(first['results']),20)
        Round.objects.create(event=self.event,created_by=self.teacher,number=24,status='cancelled',place='new',instruction='new')
        second=self.client.get(self.base+f"history/?before={first['next_cursor']}").data;self.assertEqual([x['number'] for x in second['results']],[3,2,1])
    def test_audit_search_and_invalid_cursor(self):
        self.complete();d=self.client.get(self.base+'history/audit/?q=Gate').data;self.assertEqual(len(d['results']),1)
        for suffix in ('?before=-1','?before=abc','?before=0','?before='+'9'*5000,'?q='+'x'*81,'?round_id=bad'):
            self.assertEqual(self.client.get(self.base+'history/audit/'+suffix).status_code,400)
