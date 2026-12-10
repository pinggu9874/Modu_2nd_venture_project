from django.test import TestCase
from django.utils import timezone
from gatherings.models import EventState
from .models import SosAudit, SafetyAction
from . import tests as fixtures

class DemoSosTests(TestCase):
    setUp=fixtures.OperationsTests.setUp
    cmd=fixtures.OperationsTests.cmd
    post=fixtures.OperationsTests.post
    sos=fixtures.OperationsTests.sos
    case_action=fixtures.OperationsTests.case_action

    def test_display_deduplicated_and_teacher_only(self):
        cid=self.sos()['case_id']
        url=self.base+'cases/'+str(cid)+'/displayed/'
        self.post({},self.teacher,204,url)
        self.post({},self.teacher,204,url)
        self.post({},self.other,404,url)
        self.assertEqual(SosAudit.objects.filter(kind='teacher_displayed').count(),1)

    def test_closed_removal_refusal_audited(self):
        self.member.active=False
        self.member.save()
        self.assertTrue(self.sos()['case_id'])
        EventState.objects.filter(event=self.event).update(ended_at=timezone.now())
        self.assertEqual(self.sos(status=404)['code'],'closed_removed')
        self.assertEqual(SosAudit.objects.filter(kind='closed_removed_rejected').count(),1)

    def test_atomic_note_check_and_replay(self):
        case=self.sos()['case']
        self.case_action(case,'acknowledge')
        self.case_action(case,'confirm_physical',note='합성 대역 직접 확인',verified=True,record_note=True)
        self.assertTrue(self.post(self.last)['replayed'])
        self.assertEqual(SafetyAction.objects.count(),4)

    def test_foreign_account_does_not_receive_contact(self):
        self.assertNotIn('contact',self.sos(actor=self.stranger,status=404))
        self.assertEqual(SosAudit.objects.filter(kind='unauthorized').count(),1)

    def test_replaced_device_credential_is_not_a_student_login(self):
        from rest_framework.test import APIClient
        import uuid
        api=APIClient()
        api.credentials(HTTP_AUTHORIZATION='Bearer synthetic-retired-device')
        response=api.post(self.base+'commands/',{'action':'open_sos','request_id':str(uuid.uuid4())},format='json')
        self.assertIn(response.status_code,(401,403))
        self.assertEqual(SafetyAction.objects.count(),0)

    def test_speech_uses_only_synthetic_roster_format(self):
        from fieldops.services import notices
        self.sos()
        self.assertNotIn('demo_speech',notices(self.event,self.teacher)[0])
        self.member.display_name='1조 합성가'
        self.member.save()
        self.assertEqual(notices(self.event,self.teacher)[0]['demo_speech'],'학생 SOS, 1조 합성가')
