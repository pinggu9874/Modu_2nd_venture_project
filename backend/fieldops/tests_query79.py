from datetime import timedelta
from django.test import TestCase
from django.utils import timezone
from django.contrib.auth import get_user_model
from rest_framework.test import APIClient
from gatherings.models import Round,Target,Membership,EventState
from operations.models import SafetyCase,SafetyAction
from fieldwork import tests as work
from fieldwork.models import StudentSample
from . import tests_device_cases78 as device
from .query79 import classify

class Query79Tests(TestCase):
    setUp=work.FieldWorkTests.setUp
    start=work.FieldWorkTests.start
    post=work.FieldWorkTests.post
    sample=work.FieldWorkTests.sample
    def ask(self,text,actor=None,event=None):
        self.client.force_authenticate(actor or self.teacher)
        return self.client.post(f'/api/field/events/{event or self.event.pk}/query/',{'query':text},format='json')
    def test_three_intents_and_no_guessing(self):
        self.assertEqual(classify('아직 응답하지 않은 학생 누구야?')[0],'missing')
        self.assertEqual(classify('미확인 사건 있어?')[0],'cases')
        self.assertEqual(classify('가상 김 마지막 위치'),('location','가상 김'))
        self.assertEqual(classify('모두 종료해')[0],'unsupported')
    def test_unsupported_never_executes_action(self):
        d=self.ask('행사 종료하고 다 호출해').data;self.assertEqual(d['status'],'unsupported');self.assertFalse(d['mutated'])
        self.assertEqual((SafetyAction.objects.count(),SafetyCase.objects.count(),EventState.objects.count()),(0,0,0))
    def test_students_foreign_teachers_and_anonymous_denied(self):
        for user in (self.student,self.other):self.assertIn(self.ask('미확인 사건',user).status_code,(403,404))
        self.assertIn(self.ask('미확인 사건',event=self.foreign.pk).status_code,(403,404))
        self.assertIn(APIClient().post(f'/api/field/events/{self.event.pk}/query/',{'query':'미확인 사건'},format='json').status_code,(401,403))
    def test_empty_and_oversized_and_extra_fields_rejected(self):
        for q in ('',' '*3,'a'*201):self.assertEqual(self.ask(q).status_code,400)
        self.assertEqual(self.client.post(f'/api/field/events/{self.event.pk}/query/',{'query':'미확인 사건','execute':True},format='json').status_code,400)
    def test_no_round_is_not_all_responded(self):
        self.assertIn('기록이 없습니다',self.ask('미응답 학생').data['answer'])
    def test_missing_includes_physical_only_and_round_evidence(self):
        r=Round.objects.create(event=self.event,number=1,instruction='합성',place='합성',created_by=self.teacher)
        Target.objects.create(round=r,member=self.member,display_name='합성 학생',confirmed_at=timezone.now(),confirmed_by=self.teacher)
        d=self.ask('미응답 학생').data;self.assertIn('1명',d['answer']);self.assertIn('합성 학생',d['answer']);self.assertTrue(any('호출 시각' in x for x in d['evidence']))
    def test_cases_returns_all_count_without_implicit_ack(self):
        SafetyCase.objects.bulk_create([SafetyCase(event=self.event,member=self.member,sequence=i+1,origin='student_sos',opened_by=self.student,stage_at_open='preparation') for i in range(60)])
        d=self.ask('미확인 사건 있어?').data;self.assertIn('60건',d['answer']);self.assertEqual(len(d['evidence']),51)
        self.assertFalse(SafetyCase.objects.exclude(state='open').exists());self.assertEqual(SafetyAction.objects.count(),0)
    def test_duplicate_or_unknown_name_refuses_location_lookup(self):
        self.member.display_name='합성';self.member.save()
        u=get_user_model().objects.create_user('duplicate-name79');Membership.objects.create(event=self.event,user=u,role='student',display_name='합성')
        for q in ('합성 마지막 위치','없는 이름 마지막 위치'):self.assertEqual(self.ask(q).data['status'],'ambiguous')
    def test_no_location_is_not_zero_coordinate(self):
        self.member.display_name='합성';self.member.save();d=self.ask('합성 마지막 위치').data
        self.assertIn('기록이 없습니다',d['answer']);self.assertEqual(d['evidence'],[])
    def test_old_location_displays_uncertainty_and_time(self):
        self.member.display_name='합성';self.member.save();share,_=self.start()
        raw=self.sample(share);self.post('shares/'+share['id']+'/samples',raw,self.student)
        row=StudentSample.objects.get();row.observed_at=timezone.now()-timedelta(seconds=90);row.save(update_fields=['observed_at'])
        d=self.ask('합성 마지막 위치').data;self.assertIn('현재 위치로 판단하지',d['answer']);self.assertTrue(any('정확도 5m' in x for x in d['evidence']))
        self.assertTrue(any('위도 37.0' in x for x in d['evidence']))
    def test_quarantined_location_is_not_returned(self):
        self.member.display_name='합성';self.member.save();share,_=self.start();self.post('shares/'+share['id']+'/samples',self.sample(share),self.student)
        row=StudentSample.objects.get();row.disposition='quarantined';row.save(update_fields=['disposition'])
        self.assertIn('기록이 없습니다',self.ask('합성 마지막 위치').data['answer'])

class DeviceQuery79Tests(TestCase):
    setUp=device.DeviceCases78Tests.setUp
    case=device.DeviceCases78Tests.case
    def ask(self):return self.c.post(self.url.replace('field-cases/','query/'),{'query':'미확인 사건'},format='json',HTTP_AUTHORIZATION='Device '+self.token)
    def test_scoped_device_read_and_counts(self):
        r=self.ask();self.assertEqual(r.status_code,200);self.assertEqual(r.data['session_id'],self.sid);self.assertIn('250건',r.data['answer'])
    def test_revocation_blocks_query(self):
        self.cred.revoked_at=timezone.now();self.cred.save();self.assertEqual(self.ask().status_code,401)
    def test_closed_event_blocks_device_query(self):
        EventState.objects.create(event=self.e,ended_at=timezone.now());self.assertEqual(self.ask().status_code,403)
