import uuid
from datetime import timedelta
from unittest.mock import patch
from django.test import TestCase
from django.contrib.auth import get_user_model
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event,Source
from observations.device_auth import issue_credential
from gatherings.models import Membership,EventState,Round,Target
from .models import FieldAction,FieldState
from . import services as s

class TeacherOffline80Tests(TestCase):
    def setUp(self):
        U=get_user_model();self.teacher=U.objects.create_user('offline-teacher');self.student=U.objects.create_user('offline-student')
        self.other=U.objects.create_user('offline-other');self.e=Event.objects.create(owner=self.teacher,name='Synthetic offline')
        self.m=Membership.objects.create(event=self.e,user=self.student,role='student',display_name='합성 가')
        self.source=Source.objects.create(event=self.e,kind='smartphone',modality='location',device_label='synthetic')
        self.sid=str(uuid.uuid4());s.command(self.e.pk,self.teacher,dict(request_id=str(uuid.uuid4()),action='start_session',expected_revision=0,data=dict(session_id=self.sid,label='synthetic',sources=[str(self.source.pk)])))
        self.cred,self.token,_=issue_credential(self.source.pk,self.teacher,dict(request_id=str(uuid.uuid4()),label='synthetic'))
        self.url=f'/api/device/events/{self.e.pk}/sources/{self.source.pk}/offline-checklist/'
        self.c=APIClient();self.headers={'HTTP_AUTHORIZATION':'Device '+self.token}
        self.snap=self.c.get(self.url,**self.headers).data
    def body(self,**extra):
        return dict(request_id=str(uuid.uuid4()),snapshot_token=self.snap['snapshot_token'],member_id=self.m.pk,checked=True,client_observed_at=s.iso(timezone.now()),client_sequence=1,**extra)
    def post(self,b=None):return self.c.post(self.url,b or self.body(),format='json',**self.headers)
    def test_snapshot_scope_bounded_no_coordinates(self):
        self.assertEqual(self.snap['event_id'],str(self.e.pk));self.assertEqual(self.snap['session_id'],self.sid)
        self.assertEqual(self.snap['members'],[{'id':self.m.pk,'name':'합성 가','group':'','last_response_at':None}])
        self.assertNotIn('token',self.snap);self.assertNotIn('lat',str(self.snap['members']))
    def test_snapshot_groups_place_latest_response(self):
        f=FieldState.objects.get(event=self.e);f.plan={'place':'기본 장소','groups':[{'name':'1조','members':[self.m.pk]}]};f.save()
        rd=Round.objects.create(event=self.e,number=1,instruction='합성 집합',place='실내 A',created_by=self.teacher)
        now=timezone.now();Target.objects.create(round=rd,member=self.m,display_name=self.m.display_name,acknowledged_at=now)
        d=self.c.get(self.url,**self.headers).data;self.assertEqual(d['place'],'실내 A');self.assertEqual(d['members'][0]['group'],'1조');self.assertEqual(d['members'][0]['last_response_at'],s.iso(now))
    def test_unique_audit_and_duplicate_409_exact_receipt(self):
        b=self.body();a=self.post(b);r=self.post(b)
        self.assertEqual((a.status_code,r.status_code),(201,409));self.assertTrue(r.data['duplicate'])
        self.assertEqual(a.data['command_digest'],r.data['command_digest']);self.assertEqual(a.data['wire_sha256'],r.data['wire_sha256'])
        self.assertEqual(FieldAction.objects.filter(command__action='offline_check80').count(),1)
    def test_changed_duplicate_never_acknowledged(self):
        b=self.body();self.assertEqual(self.post(b).status_code,201);b['checked']=False
        r=self.post(b);self.assertEqual(r.status_code,409);self.assertNotIn('wire_sha256',r.data)
    def test_reverse_arrival_is_append_only_and_not_attendance(self):
        b=self.body();b['client_sequence']=2;self.assertEqual(self.post(b).status_code,201)
        a=self.body();a['client_sequence']=1;a['checked']=False;self.assertEqual(self.post(a).status_code,201)
        self.assertEqual(FieldAction.objects.filter(command__action='offline_check80').count(),2);self.assertFalse(Target.objects.exists())
        self.assertTrue(all(not x['attendance_mutated'] for x in FieldAction.objects.filter(command__action='offline_check80').values_list('result',flat=True)))
    def test_closed_event_keeps_late_evidence_review_required(self):
        b=self.body();EventState.objects.create(event=self.e,ended_at=timezone.now());r=self.post(b)
        self.assertEqual(r.status_code,201);self.assertEqual(r.data['reason'],'event_closed');self.assertEqual(r.data['disposition'],'review_required')
        self.assertEqual(self.c.get(self.url,**self.headers).status_code,403)
    def test_removed_member_is_review_only(self):
        self.m.active=False;self.m.save();r=self.post();self.assertEqual(r.status_code,201);self.assertEqual(r.data['reason'],'membership_changed')
    def test_revoked_device_cannot_read_or_submit(self):
        self.cred.revoked_at=timezone.now();self.cred.save();self.assertEqual(self.post().status_code,401);self.assertEqual(self.c.get(self.url,**self.headers).status_code,401)
    def test_teacher_deactivation_cannot_submit(self):
        self.teacher.is_active=False;self.teacher.save();self.assertIn(self.post().status_code,(401,403))
    def test_forged_token(self):
        b=self.body();b['snapshot_token']+='x';self.assertEqual(self.post(b).status_code,400)
    def test_expired_snapshot(self):
        with patch('django.core.signing.time.time',return_value=timezone.now().timestamp()+13*3600):self.assertEqual(self.post().status_code,400)
    def test_foreign_event_and_member(self):
        other=Event.objects.create(owner=self.other,name='foreign');m=Membership.objects.create(event=other,user=self.student,role='student',display_name='다른 학생')
        b=self.body();b['member_id']=m.pk;self.assertEqual(self.post(b).status_code,403)
        self.assertIn(self.c.post(self.url.replace(str(self.e.pk),str(other.pk)),self.body(),format='json',**self.headers).status_code,(403,404))
    def test_clock_future_is_review_not_false_attendance(self):
        b=self.body();b['client_observed_at']=s.iso(timezone.now()+timedelta(hours=1));r=self.post(b)
        self.assertEqual(r.status_code,201);self.assertEqual(r.data['reason'],'client_time_uncertain')
    def test_wrong_types_and_empty_body(self):
        for k,v in [('checked',1),('member_id',True),('client_sequence',-1)]:
            b=self.body();b[k]=v;self.assertEqual(self.post(b).status_code,400)
        self.assertEqual(self.c.post(self.url,b'',content_type='application/json',**self.headers).status_code,400)
    def test_web_teacher_and_actor_required(self):
        url=f'/api/field/events/{self.e.pk}/offline-checklist/';c=APIClient();c.force_authenticate(self.teacher)
        snap=c.get(url).data;b=self.body();b['snapshot_token']=snap['snapshot_token']
        self.assertEqual(c.post(url,b,format='json').status_code,403)
        self.assertEqual(c.post(url,b,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.teacher.pk)).status_code,201)
        c.force_authenticate(self.student);self.assertEqual(c.get(url).status_code,403)
    def test_web_token_cannot_cross_to_device(self):
        c=APIClient();c.force_authenticate(self.teacher);snap=c.get(f'/api/field/events/{self.e.pk}/offline-checklist/').data
        b=self.body();b['snapshot_token']=snap['snapshot_token'];self.assertEqual(self.post(b).status_code,403)


from django.test import TransactionTestCase
from django.db import connections
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier

class TeacherOffline80ConcurrencyTests(TransactionTestCase):
    def test_cross_event_same_actor_request_race_is_conflict_not_500(self):
        teacher=get_user_model().objects.create_user('race-teacher')
        student=get_user_model().objects.create_user('race-student')
        rid=str(uuid.uuid4());jobs=[]
        for n in range(2):
            e=Event.objects.create(owner=teacher,name='Synthetic race '+str(n))
            m=Membership.objects.create(event=e,user=student,role='student',display_name='합성')
            c=APIClient();c.force_authenticate(teacher);url=f'/api/field/events/{e.pk}/offline-checklist/'
            snap=c.get(url).data
            jobs.append((url,dict(request_id=rid,snapshot_token=snap['snapshot_token'],member_id=m.pk,checked=True,client_observed_at=s.iso(timezone.now()),client_sequence=1)))
        gate=Barrier(2);original=FieldAction.objects.create
        def create(**kwargs):
            gate.wait(timeout=10)
            return original(**kwargs)
        def send(job):
            connections.close_all()
            try:
                c=APIClient();c.force_authenticate(teacher)
                r=c.post(job[0],job[1],format='json',HTTP_X_WORKFLOW_ACTOR=str(teacher.pk))
                return r.status_code
            finally:connections.close_all()
        with patch.object(FieldAction.objects,'create',side_effect=create),ThreadPoolExecutor(max_workers=2) as pool:
            codes=list(pool.map(send,jobs))
        self.assertEqual(sorted(codes),[201,409])
        self.assertEqual(FieldAction.objects.filter(actor=teacher,request_id=rid).count(),1)
