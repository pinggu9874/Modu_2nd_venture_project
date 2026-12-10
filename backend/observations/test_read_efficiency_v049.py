"""Query budgets plus scope, ordering and read-only guarantees for v049."""
import uuid
from datetime import timedelta
from unittest.mock import patch
from django.contrib.auth import get_user_model
from django.db import connection
from django.test import TestCase
from django.test.utils import CaptureQueriesContext
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event, Source, Observation
from gatherings.models import Membership, EventState
from operations.models import SafetyCase
from enrollment.models import Invitation
from risk_reviews.models import RiskResult, TeacherReview, Evidence


class ReadEfficiencyTests(TestCase):
    def setUp(self):
        U=get_user_model()
        self.owner=U.objects.create_user(username='eff-owner')
        self.student=U.objects.create_user(username='eff-student')
        self.other=U.objects.create_user(username='eff-other')
        self.event=Event.objects.create(owner=self.owner,name='Synthetic efficiency event')
        self.member=Membership.objects.create(event=self.event,user=self.student,role='student',display_name='Synthetic student')
        self.client=APIClient();self.client.force_authenticate(self.owner)
        self.now=timezone.now()

    def source(self,event=None,**kw):
        return Source.objects.create(event=event or self.event,device_label='Synthetic',kind='development',modality='location',**kw)

    def observation(self,source,**kw):
        return Observation.objects.create(**dict(dict(source=source,producer=self.owner,request_id=uuid.uuid4(),
            fingerprint='fixture',status='observed',observed_at=self.now,received_at=self.now,payload={'synthetic':True}),**kw))

    def result(self,event=None):
        return RiskResult.objects.create(event=event or self.event,request_id=uuid.uuid4(),fingerprint='fixture',
            adapter_version='fixture-v1',state='candidate',title='Synthetic',explanation='Synthetic')

    def get(self,path,maximum):
        with CaptureQueriesContext(connection) as q: response=self.client.get(path)
        self.assertEqual(response.status_code,200,response.data)
        self.assertLessEqual(len(q),maximum,[x['sql'] for x in q])
        self.assertFalse(any(x['sql'].lstrip().upper().startswith(('INSERT','UPDATE','DELETE')) for x in q))
        return response.data

    def test_status_100_sources_constant_queries_and_no_payload_select(self):
        for _ in range(100):self.observation(self.source())
        with CaptureQueriesContext(connection) as q:data=self.get(f'/api/input/events/{self.event.pk}/status/',3)
        self.assertEqual(len(data['streams']),100)
        self.assertTrue(all(x['assessment']['input_state']=='available' for x in data['streams']))
        self.assertFalse(any('"payload"' in x['sql'] for x in q))

    def test_status_empty_source_and_empty_event(self):
        path=f'/api/input/events/{self.event.pk}/status/'
        self.assertEqual(self.get(path,3)['configuration_state'],'no_sources_registered')
        self.source();row=self.get(path,3)['streams'][0]
        self.assertIsNone(row['latest_observation_id']);self.assertIn('no_observation',row['assessment']['reasons'])

    def test_status_receipt_order_not_device_time_and_tie_uuid(self):
        source=self.source()
        self.observation(source,id=uuid.UUID(int=1))
        latest=self.observation(source,id=uuid.UUID(int=2),observed_at=self.now-timedelta(days=1),status='error',error_code='unavailable')
        row=self.get(f'/api/input/events/{self.event.pk}/status/',3)['streams'][0]
        self.assertEqual(row['latest_observation_id'],str(latest.pk));self.assertIn('input_error',row['assessment']['reasons'])

    def test_status_frozen_clock_skew_and_disabled_media_are_unavailable(self):
        source=self.source(enabled=False);source.modality='video';source.save()
        self.observation(source,clock_skew=True)
        reasons=self.get(f'/api/input/events/{self.event.pk}/status/',3)['streams'][0]['assessment']['reasons']
        self.assertTrue({'clock_skew','source_disabled','media_not_verified'}.issubset(reasons))

    def test_status_cross_event_and_owner_permission(self):
        foreign=Event.objects.create(owner=self.other,name='Foreign');self.observation(self.source(foreign))
        self.assertEqual(self.get(f'/api/input/events/{self.event.pk}/status/',3)['streams'],[])
        self.assertEqual(self.client.get(f'/api/input/events/{foreign.pk}/status/').status_code,404)

    def test_results_50_items_latest_revision_and_pagination(self):
        for _ in range(51):
            r=self.result()
            for revision,state in [(2,'action_recorded'),(1,'reviewing')]:
                TeacherReview.objects.create(result=r,actor=self.owner,request_id=uuid.uuid4(),fingerprint='fixture',revision=revision,state=state,note='Synthetic')
        data=self.get(f'/api/risk/events/{self.event.pk}/results/?limit=50',2)
        self.assertEqual(len(data['results']),50);self.assertTrue(data['truncated']);self.assertEqual(data['next_offset'],50)
        self.assertTrue(all(x['revision']==2 and x['review_state']=='action_recorded' for x in data['results']))

    def test_results_without_reviews_remain_pending(self):
        self.result();data=self.get(f'/api/risk/events/{self.event.pk}/results/',2)['results'][0]
        self.assertEqual((data['revision'],data['review_state']),(0,'pending'))

    def test_detail_multiple_evidence_same_source_superseded_and_snapshot_preserved(self):
        source=self.source();result=self.result();snap={'original':'keep'}
        for i in range(1,21):
            obs=self.observation(source,id=uuid.UUID(int=i))
            Evidence.objects.create(result=result,observation=obs,snapshot=snap)
        data=self.get(f'/api/risk/events/{self.event.pk}/results/{result.pk}/',5)
        self.assertEqual(len(data['evidence']),20);self.assertEqual(sum(x['superseded'] for x in data['evidence']),19)
        self.assertTrue(all(x['at_result']==snap for x in data['evidence']))
        self.assertTrue(all(x.snapshot==snap for x in Evidence.objects.all()))

    def test_result_access_revoked_and_foreign_event(self):
        result=self.result();self.client.force_authenticate(self.other)
        self.assertEqual(self.client.get(f'/api/risk/events/{self.event.pk}/results/').status_code,404)
        self.assertEqual(self.client.get(f'/api/risk/events/{self.event.pk}/results/{result.pk}/').status_code,404)

    def case(self,event,member,sequence=1,**kw):
        return SafetyCase.objects.create(event=event,member=member,sequence=sequence,origin='student_sos',opened_by=member.user,stage_at_open='preparation',**kw)

    def test_operation_events_100_owner_events_constant_queries(self):
        for _ in range(100): Event.objects.create(owner=self.owner,name='Synthetic')
        data=self.get('/api/operations/events/',4)
        self.assertEqual(len(data['results']),100);self.assertTrue(data['truncated'])
        self.assertTrue(all(x['role']=='teacher' and x['unresolved_count']==0 for x in data['results']))

    def test_operations_student_counts_only_own_cases_teacher_sees_all(self):
        another=Membership.objects.create(event=self.event,user=self.other,role='student',display_name='Other')
        self.case(self.event,self.member);self.case(self.event,another,2)
        self.client.force_authenticate(self.student)
        row=self.get('/api/operations/events/',4)['results'][0]
        self.assertEqual((row['role'],row['unresolved_count']),('student',1))
        self.member.role='teacher';self.member.save(update_fields=['role'])
        row=self.get('/api/operations/events/',4)['results'][0]
        self.assertEqual((row['role'],row['unresolved_count']),('teacher',2))

    def test_operations_owner_override_inactive_membership_and_current_account(self):
        Membership.objects.create(event=self.event,user=self.owner,role='student',active=False,display_name='Owner')
        self.assertEqual(self.get('/api/operations/events/',4)['results'][0]['role'],'teacher')
        self.client.force_authenticate(self.student)
        self.member.active=False;self.member.save(update_fields=['active'])
        self.assertEqual(self.get('/api/operations/events/',4)['results'],[])
        get_user_model().objects.filter(pk=self.student.pk).update(is_active=False)
        self.assertEqual(self.client.get('/api/operations/events/').status_code,404)

    def test_operations_closed_event_and_resolved_counts(self):
        EventState.objects.create(event=self.event,ended_at=self.now)
        self.case(self.event,self.member,state='resolved',physical_confirmed_at=self.now,physical_confirmed_by=self.owner,resolved_at=self.now,resolved_by=self.owner,resolution_code='directly_checked')
        row=self.get('/api/operations/events/',4)['results'][0]
        self.assertEqual((row['phase'],row['unresolved_count']),('closed',0))

    def invite(self,user,event=None,**kw):
        return Invitation.objects.create(event=event or self.event,target=user,issuer=self.owner,display_name='Synthetic',
            token_hash='synthetic-not-token',expires_at=self.now+timedelta(minutes=10),**kw)

    def test_invites_batch_membership_exact_invitation_binding(self):
        for i in range(30):self.invite(get_user_model().objects.create_user(username=f'eff-invite-{i}'))
        inv=self.invite(self.student,status='approved')
        self.member.join_invitation_id=inv.pk;self.member.save(update_fields=['join_invitation_id'])
        data=self.get(f'/api/enrollment/events/{self.event.pk}/invitations/',8)
        self.assertEqual(sum(x['membership_active'] for x in data['results']),1)
        self.member.join_invitation_id=uuid.uuid4();self.member.save(update_fields=['join_invitation_id'])
        self.assertFalse(any(x['membership_active'] for x in self.get(f'/api/enrollment/events/{self.event.pk}/invitations/',8)['results']))

    def test_mine_revoked_and_reapproved_do_not_reactivate_old_invitation(self):
        old=self.invite(self.student,status='revoked',claimed_at=self.now)
        fresh=self.invite(self.student,status='approved',claimed_at=self.now)
        self.member.join_invitation_id=fresh.pk;self.member.save(update_fields=['join_invitation_id'])
        self.client.force_authenticate(self.student)
        rows=self.get('/api/enrollment/mine/',1)['results'];byid={x['id']:x for x in rows}
        self.assertFalse(byid[str(old.pk)]['membership_active']);self.assertTrue(byid[str(fresh.pk)]['membership_active'])
