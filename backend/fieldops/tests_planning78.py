import uuid
from unittest.mock import patch
from django.test import TestCase,override_settings
from django.contrib.auth import get_user_model
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event,Source
from gatherings.models import Membership,EventState
from .models import FieldAction,StorageUsage,FieldState
from .planning78 import assess,estimate
from .storage import limits

class Planning78Tests(TestCase):
    def test_native_preparation_link_shows_mismatch_without_changing_default(self):
        self.client.force_login(self.teacher)
        before=(FieldAction.objects.count(),StorageUsage.objects.count())
        result=self.client.get(f'/api/field/events/{self.event.pk}/storage-profile/')
        self.assertContains(result,'시작 전 폰·서버 한도 확인')
        self.assertContains(result,'한도 불일치 경고')
        self.assertContains(result,'현재 256MiB')
        self.assertEqual(before,(FieldAction.objects.count(),StorageUsage.objects.count()))
    def setUp(self):
        self.teacher=get_user_model().objects.create_user('planner')
        self.student=get_user_model().objects.create_user('reader')
        self.event=Event.objects.create(owner=self.teacher,name='Synthetic plan')
        Membership.objects.create(event=self.event,user=self.student,role='student',display_name='합성')
        self.url=f'/api/field/events/{self.event.pk}/storage-plan/'
        self.client=APIClient();self.client.force_authenticate(self.teacher)
    def post(self,**kw):
        return self.client.post(self.url,dict(request_id=str(uuid.uuid4()),hours=4,teachers=1,**kw),format='json',HTTP_X_WORKFLOW_ACTOR=str(self.teacher.pk))
    def test_estimate_scaling_and_byte_packet_caps(self):
        one=estimate(1,1);four=estimate(4,1);two=estimate(4,2)
        self.assertGreaterEqual(four['phone_bytes_per_device'],one['phone_bytes_per_device']*4-4)
        self.assertEqual(two['field_bytes'],four['field_bytes']*2)
        d=assess(self.event,4,1);codes={w['code'] for w in d['warnings']}
        self.assertIn('MEDIA_SOURCE_PACKETS',codes);self.assertIn('PHONE_PROFILE',codes)
        self.assertEqual(d['recommended_phone_mib'],3072)
    def test_advisory_does_not_mutate_limits_or_usage(self):
        before=limits();self.assertEqual(self.post().status_code,200)
        self.assertEqual(limits(),before);self.assertEqual(StorageUsage.objects.count(),0)
        self.assertEqual(FieldAction.objects.get().command['action'],'storage_plan78')
    def test_global_existing_usage_is_included(self):
        StorageUsage.objects.create(scope='global',field_bytes=1234,media_bytes=5678,media_packets=5)
        StorageUsage.objects.create(scope='event:'+str(self.event.pk),field_bytes=100,media_bytes=200)
        src=Source.objects.create(event=self.event,kind='meta_glasses',modality='video',device_label='synthetic')
        StorageUsage.objects.create(scope='source:'+str(src.pk),media_bytes=200,media_packets=2)
        d=assess(self.event,1,1);p=d['projected'];req=d['required_including_existing']
        self.assertEqual(req['FIELD_STORAGE_LIMIT_BYTES'],p['field_bytes']+1234)
        self.assertEqual(req['TOTAL_STORAGE_LIMIT_BYTES'],p['event_bytes']+6912)
        self.assertEqual(req['EVENT_STORAGE_LIMIT_BYTES'],p['event_bytes']+300)
        self.assertEqual(req['MEDIA_SOURCE_LIMIT_BYTES'],p['source_bytes']+200)
    def test_plan_identity_retry_and_changed_payload(self):
        d=dict(request_id=str(uuid.uuid4()),hours=1,teachers=1)
        a=self.client.post(self.url,d,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.teacher.pk))
        b=self.client.post(self.url,d,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.teacher.pk))
        self.assertEqual(a.data,b.data);self.assertEqual(FieldAction.objects.count(),1)
        d['hours']=4
        self.assertEqual(self.client.post(self.url,d,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.teacher.pk)).status_code,409)
    def test_read_reflects_latest_usage_not_old_saved_snapshot(self):
        self.post();StorageUsage.objects.create(scope='global',field_bytes=1000)
        d=self.client.get(self.url).data
        self.assertEqual(d['hours'],4);self.assertEqual(d['selection']['by'],self.teacher.pk)
        self.assertEqual(d['required_including_existing']['FIELD_STORAGE_LIMIT_BYTES'],d['projected']['field_bytes']+1000)
    def test_closed_and_started_event_cannot_choose(self):
        EventState.objects.create(event=self.event,ended_at=timezone.now());self.assertEqual(self.post().status_code,409)
        self.assertEqual(FieldAction.objects.count(),0)
    def test_mode_outside_preparation(self):
        FieldState.objects.create(event=self.event,mode='moving');self.assertEqual(self.post().status_code,409)
    def test_student_and_cross_event_and_anonymous_denied(self):
        self.client.force_authenticate(self.student);self.assertEqual(self.client.get(self.url).status_code,403)
        other=Event.objects.create(owner=self.student,name='other')
        self.client.force_authenticate(self.teacher)
        self.assertIn(self.client.get(f'/api/field/events/{other.pk}/storage-plan/').status_code,(403,404))
        self.client.force_authenticate(None);self.assertIn(self.client.get(self.url).status_code,(401,403))
    def test_input_and_actor_boundaries(self):
        for hours,teachers in [(True,1),(2,1),(4,0),(4,11),(4,'2')]:
            d=dict(request_id=str(uuid.uuid4()),hours=hours,teachers=teachers)
            self.assertEqual(self.client.post(self.url,d,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.teacher.pk)).status_code,400)
        self.assertEqual(self.client.post(self.url,{},format='json').status_code,403)
    def test_disk_probe_failure_is_warning(self):
        with patch('fieldops.planning78.storage.free_ok',side_effect=OSError):
            self.assertIn('SERVER_DISK_UNAVAILABLE',{w['code'] for w in assess(self.event,1,1)['warnings']})
    def test_large_teacher_count_exceeds_phone_profiles_independently(self):
        d=assess(self.event,4,10)
        self.assertEqual(d['recommended_phone_mib'],3072)
        self.assertGreater(d['required_including_existing']['TOTAL_STORAGE_LIMIT_BYTES'],10<<30)
