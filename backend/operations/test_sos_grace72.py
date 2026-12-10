import uuid
from django.test import TestCase
from django.utils import timezone
from operations import tests as fixtures
from gatherings.models import EventState, Membership
from .models import SafetyCase


class RemovedStudentSosTests(TestCase):
    setUp = fixtures.OperationsTests.setUp
    post = fixtures.OperationsTests.post
    get = fixtures.OperationsTests.get
    cmd = fixtures.OperationsTests.cmd
    sos = fixtures.OperationsTests.sos
    lookup = fixtures.OperationsTests.lookup

    def test_only_sos_until_event_end(self):
        self.member.active = False
        self.member.save(update_fields=['active'])
        listed = self.get('/api/operations/events/', self.student)
        self.assertEqual(listed['results'], [])
        self.assertEqual(listed['sos_only_events'], [{'id':str(self.event.pk),'name':self.event.name,'role':'sos_only'}])
        result = self.sos(message='need help')
        self.assertIsNone(result['case'])
        saved = self.last.copy()
        self.assertTrue(self.post(saved, self.student)['replayed'])
        self.assertEqual(self.lookup(saved, self.student)['state'], 'committed')
        self.get(actor=self.student, status=404)
        self.get(self.base+'cases/', self.student, 404)
        self.get(f'/api/field/events/{self.event.pk}/snapshot/', self.student, 404)
        teacher = self.get(actor=self.teacher)
        self.assertTrue(teacher['cases'][0]['opened_while_removed'])
        EventState.objects.filter(event=self.event).update(ended_at=timezone.now())
        self.sos(status=404)
        self.assertEqual(self.get('/api/operations/events/',self.student)['sos_only_events'], [])
        self.assertEqual(SafetyCase.objects.count(), 1)
        self.member.active = True
        self.member.save(update_fields=['active'])
        late = self.sos()['case']
        self.assertEqual(late['stage_at_open'], 'closed_late')
        self.assertFalse(late['opened_while_removed'])
        self.assertTrue(SafetyCase.objects.get(pk=result['case_id']).opened_while_removed)

    def test_no_new_permission_for_foreign_teacher_or_disabled_account(self):
        self.sos(actor=self.stranger,status=404)
        self.teacher_member.active=False
        self.teacher_member.save(update_fields=['active'])
        self.sos(actor=self.teacher,status=404)
        Membership.objects.filter(pk=self.member.pk).update(active=False)
        self.student.is_active=False
        self.student.save(update_fields=['is_active'])
        self.sos(status=404)
        self.assertFalse(SafetyCase.objects.exists())
