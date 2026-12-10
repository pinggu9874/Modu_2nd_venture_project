import copy
from django.test import TestCase
from django.utils import timezone
from . import tests as field
from . import tests_teacher_offline80 as offline
from operations import tests as ops
from operations.models import SafetyCase

class ReceiptBoundaries(TestCase):
    setUp=field.FieldTests.setUp
    cmd=field.FieldTests.cmd
    packet=field.FieldTests.packet
    post=field.FieldTests.post

    def test_revoked_credential_cannot_recover_prior_success(self):
        packet=self.packet()
        self.assertEqual(self.post(packet).status_code,200)
        self.cred.revoked_at=timezone.now();self.cred.save()
        self.assertEqual(self.post(packet).status_code,401)

    def test_audio_token_cannot_probe_existing_location_receipt(self):
        packet=self.packet()
        self.assertEqual(self.post(packet).status_code,200)
        self.assertEqual(self.post(packet,self.atoken).status_code,403)

    def test_changed_replay_original_still_recoverable(self):
        packet=self.packet();original=self.post(packet)
        changed=copy.deepcopy(packet);changed['payload']['accuracy_m']=42
        self.assertEqual(self.post(changed).status_code,409)
        self.assertEqual(self.post(packet).data,original.data)

    def test_wrong_session_cannot_read_bound_receipt(self):
        packet=self.packet();self.assertEqual(self.post(packet).status_code,200)
        self.assertIn(self.post(dict(packet,session_id=field.uid())).status_code,(403,409))

class OfflineBoundaries(TestCase):
    setUp=offline.TeacherOffline80Tests.setUp
    body=offline.TeacherOffline80Tests.body
    post=offline.TeacherOffline80Tests.post

    def test_revocation_after_local_receipt_blocks_replay(self):
        packet=self.body();self.assertEqual(self.post(packet).status_code,201)
        self.cred.revoked_at=timezone.now();self.cred.save()
        self.assertEqual(self.post(packet).status_code,401)

    def test_deactivated_teacher_cannot_discover_old_snapshot(self):
        self.user_deactivate()
        self.assertIn(self.c.get(self.url,**self.headers).status_code,(401,403))

    def user_deactivate(self):
        self.e.owner.is_active=False;self.e.owner.save()

    def test_forged_snapshot_cannot_replay_known_id(self):
        packet=self.body();self.assertEqual(self.post(packet).status_code,201)
        self.assertIn(self.post(dict(packet,snapshot_token='forged')).status_code,(400,403,409))

class SosBoundaries(TestCase):
    setUp=ops.OperationsTests.setUp
    post=ops.OperationsTests.post
    cmd=ops.OperationsTests.cmd
    sos=ops.OperationsTests.sos

    def test_repeat_from_original_actor_returns_one_case(self):
        first=self.sos();retry=self.post(self.last,self.student)
        self.assertEqual(first['case']['id'],retry['case']['id'])
        self.assertEqual(SafetyCase.objects.count(),1)

    def test_stranger_cannot_use_a_known_command_uuid(self):
        self.sos()
        self.c.force_authenticate(self.stranger)
        result=self.c.post(self.base+'commands/',self.last,format='json')
        self.assertIn(result.status_code,(403,404))
        self.assertEqual(SafetyCase.objects.count(),1)

    def test_deactivated_student_cannot_read_incident(self):
        self.sos();self.student.is_active=False;self.student.save()
        self.c.force_authenticate(self.student)
        # Even an injected test identity must fail the membership policy.
        result=self.c.get(self.base+'snapshot/')
        self.assertIn(result.status_code,(401,403,404))
