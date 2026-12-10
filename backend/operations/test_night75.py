import uuid
from django.contrib.auth import get_user_model
from django.test import TestCase, override_settings, TransactionTestCase
from django.utils import timezone
from rest_framework.test import APIClient
from gatherings.models import EventState, Membership
from .models import SafetyAction,SafetyCase
from . import tests as fx, test_concurrency as racing

class ReportTests(TestCase):
    setUp=fx.OperationsTests.setUp
    def report(self,actor,query=''):
        self.c.force_authenticate(actor)
        return self.c.get(self.base+'report/'+query)
    def close(self):EventState.objects.update_or_create(event=self.event,defaults={'ended_at':timezone.now()})
    def test_ended_event_teacher_only(self):
        self.assertEqual(self.report(self.owner).status_code,409);self.close()
        for user in (self.owner,self.teacher):self.assertContains(self.report(user),'행사 보고서')
        for user in (self.student,self.stranger):self.assertEqual(self.report(user).status_code,404)
        self.assertFalse(APIClient().get(self.base+'report/').status_code==200)
    def test_pdf_scoped_to_synthetic_event(self):
        self.close();self.assertEqual(self.report(self.owner,'?print=1').status_code,404)
        with override_settings(SYNTHETIC_REPORT_EVENT_IDS={str(self.event.pk)}):
            r=self.report(self.owner,'?print=1');self.assertContains(r,'PDF로 저장')
            self.assertEqual(self.report(self.student,'?print=1').status_code,404)
            self.assertIn('no-store',r['Cache-Control'].split(', '))
    def test_public_fields_only_and_markup_escaped(self):
        self.event.name='<img src=x>';self.event.save();self.close()
        r=self.report(self.owner);self.assertContains(r,'&lt;img src=x&gt;');self.assertNotContains(r,'ops-student')
        self.assertNotContains(r,'latitude');self.assertContains(r,'미확인')
    def test_foreign_event_membership_cannot_access(self):
        self.close();self.assertEqual(self.report(self.stranger,'?print=1').status_code,404)
    def test_invalid_report_parameter(self):
        self.close();self.assertEqual(self.report(self.owner,'?latitude=1').status_code,400)
    def test_revoked_invitation_visible_even_without_round(self):
        from datetime import timedelta
        from django.utils import timezone
        from enrollment.models import Invitation,EnrollmentReceipt
        inv=Invitation.objects.create(event=self.event,target=self.student,issuer=self.owner,display_name='합성 해제 예시',expires_at=timezone.now()+timedelta(minutes=10),token_hash='0'*64,status='revoked')
        EnrollmentReceipt.objects.create(invitation=inv,actor=self.owner,request_id=uuid.uuid4(),digest='a'*64,command={'action':'revoke','reason':'비공개 사유'},result={})
        self.close();r=self.report(self.owner)
        self.assertContains(r,'합성 해제 예시');self.assertContains(r,'명단 해제');self.assertNotContains(r,'비공개 사유')

class StudentHandoverTests(TestCase):
    setUp=fx.OperationsTests.setUp

    def test_old_and_replacement_student_sessions_retry_same_logical_sos(self):
        old,new=APIClient(),APIClient()
        for phone in (old,new):phone.force_login(self.student)
        body={'request_id':str(uuid.uuid4()),'action':'open_sos'}
        url=self.base+'commands/'
        first=old.post(url,body,format='json')
        retry=new.post(url,body,format='json')
        self.assertEqual((first.status_code,retry.status_code),(200,200))
        self.assertEqual(first.data['case_id'],retry.data['case_id'])
        self.assertEqual(SafetyCase.objects.filter(event=self.event,origin='student_sos').count(),1)
        old.logout()
        self.assertIn(old.post(url,{**body,'request_id':str(uuid.uuid4())},format='json').status_code,(401,403))
        self.assertEqual(SafetyCase.objects.filter(event=self.event,origin='student_sos').count(),1)

class ConcurrentTests(TransactionTestCase):
    setUp=racing.OperationsConcurrencyTests.setUp
    post=racing.OperationsConcurrencyTests.post
    race=racing.OperationsConcurrencyTests.race
    def run_case(self,case,action,actor,**kw):
        return self.post(self.event.pk,dict(case_id=case,expected_revision=SafetyCase.objects.get(pk=case).revision,action=action,request_id=str(uuid.uuid4()),**kw),actor)
    def test_two_different_teachers_ack_and_close(self):
        second=get_user_model().objects.create_user('demo75-second')
        Membership.objects.create(event=self.event,user=second,role='teacher',display_name='합성 교사 B')
        _,opened=self.post(self.event.pk,dict(action='open_sos',request_id=str(uuid.uuid4())),self.student.pk);case=opened['case_id']
        for action in ('acknowledge','resolve'):
            if action=='resolve':
                code,_=self.run_case(case,'confirm_physical',self.owner.pk,verified=True,record_note=True,note='합성 직접 확인')
                self.assertEqual(code,200)
            revision=SafetyCase.objects.get(pk=case).revision
            jobs=[(self.event.pk,dict(action=action,case_id=case,expected_revision=revision,request_id=str(uuid.uuid4()),**({'resolution_code':'directly_checked','verified':True,'note':'합성 종료'} if action=='resolve' else {})),actor.pk) for actor in (second,self.owner)]
            results=self.race(jobs);self.assertEqual(sorted(x[0] for x in results),[200,409],results)
            self.assertEqual(SafetyAction.objects.filter(case_id=case,action=action).count(),1)
        self.assertEqual(SafetyCase.objects.get(pk=case).state,'resolved')
