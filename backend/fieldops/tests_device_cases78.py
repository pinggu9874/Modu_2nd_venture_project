import uuid
from unittest.mock import patch
from django.test import TestCase
from django.contrib.auth import get_user_model
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event,Source
from observations.device_auth import issue_credential
from gatherings.models import Membership,EventState
from operations.models import SafetyCase
from . import services as s

class DeviceCases78Tests(TestCase):
    def setUp(self):
        self.u=get_user_model().objects.create_user('synthetic-teacher')
        self.student=get_user_model().objects.create_user('synthetic-student')
        self.e=Event.objects.create(owner=self.u,name='Synthetic pages')
        self.m=Membership.objects.create(event=self.e,user=self.student,role='student',display_name='합성 학생')
        self.src=Source.objects.create(event=self.e,kind='smartphone',modality='location',device_label='synthetic')
        self.sid=str(uuid.uuid4())
        s.command(self.e.pk,self.u,dict(request_id=str(uuid.uuid4()),action='start_session',expected_revision=0,data=dict(session_id=self.sid,label='synthetic',sources=[str(self.src.pk)])))
        self.cred,self.token,_=issue_credential(self.src.pk,self.u,dict(request_id=str(uuid.uuid4()),label='synthetic'))
        self.url=f'/api/device/events/{self.e.pk}/sources/{self.src.pk}/field-cases/'
        self.c=APIClient()
        SafetyCase.objects.bulk_create([self.case(n) for n in range(1,251)])
    def case(self,n):
        return SafetyCase(event=self.e,member=self.m,sequence=n,origin='student_sos',opened_by=self.student,stage_at_open='activity')
    def get(self,cursor=None):
        return self.c.get(self.url,{'cursor':cursor} if cursor else {},HTTP_AUTHORIZATION='Device '+self.token)
    def test_250_exact_ids_bounded_pages_no_implicit_ack(self):
        found=[];cursor=None
        for _ in range(5):
            d=self.get(cursor).data;self.assertEqual(len(d['results']),50)
            found.extend(x['id'] for x in d['results']);cursor=d['next_cursor']
        self.assertIsNone(cursor);self.assertEqual(len(set(found)),250)
        self.assertFalse(SafetyCase.objects.exclude(state='open').exists())
    def test_insert_between_pages_does_not_duplicate_or_skip_old(self):
        d=self.get().data;SafetyCase.objects.create(**{k:v for k,v in self.case(251).__dict__.items() if k!='_state'})
        ids=[x['sequence'] for x in d['results']]
        while d['next_cursor']:
            d=self.get(d['next_cursor']).data;ids.extend(x['sequence'] for x in d['results'])
        self.assertEqual(ids,[str(n) for n in range(250,0,-1)])
        self.assertEqual(self.get().data['results'][0]['sequence'],'251')
    def test_bad_and_expired_cursor_rejected(self):
        cursor=self.get().data['next_cursor']
        self.assertEqual(self.get(cursor+'bad').status_code,400)
        with patch('django.core.signing.time.time',return_value=timezone.now().timestamp()+400):
            self.assertEqual(self.get(cursor).status_code,400)
    def test_auth_revocation_clears_access(self):
        cursor=self.get().data['next_cursor'];self.cred.revoked_at=timezone.now();self.cred.save()
        self.assertEqual(self.get(cursor).status_code,401)
    def test_closed_event_no_history_via_device(self):
        EventState.objects.create(event=self.e,ended_at=timezone.now());self.assertEqual(self.get().status_code,403)
    def test_cross_source_or_event_forbidden(self):
        other=Event.objects.create(owner=self.u,name='other')
        url=self.url.replace(str(self.e.pk),str(other.pk))
        self.assertIn(self.c.get(url,HTTP_AUTHORIZATION='Device '+self.token).status_code,(403,404))
        self.assertIn(self.c.get(self.url).status_code,(401,403))

    def test_valid_signature_does_not_allow_a_different_session_cursor(self):
        from django.core import signing
        token=self.get().data['next_cursor']
        data=signing.loads(token,salt='device-cases78')
        data['session']=str(uuid.uuid4())
        other=signing.dumps(data,salt='device-cases78',compress=True)
        self.assertEqual(self.get(other).status_code,403)

    def test_teacher_account_deactivation_revokes_device_history(self):
        token=self.get().data['next_cursor']
        self.u.is_active=False;self.u.save(update_fields=['is_active'])
        self.assertIn(self.get(token).status_code,(401,403))

    def test_session_end_revokes_existing_page_cursor(self):
        token=self.get().data['next_cursor']
        s.command(self.e.pk,self.u,dict(request_id=str(uuid.uuid4()),action='end_session',expected_revision=0,data=dict(session_id=self.sid)))
        self.assertEqual(self.get(token).status_code,403)
