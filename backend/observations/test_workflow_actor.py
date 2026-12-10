"""Device bearer and browser workflow identity must remain separate."""
from datetime import timedelta
from django.test import TestCase
from django.utils import timezone
from rest_framework.test import APIClient
from .models import DeviceCredential, Observation
from .test_device_auth import Setup


class WorkflowActorTests(Setup, TestCase):
    def control_url(self):
        return self.url.replace('observations/', 'control/')

    def assert_header_denied(self, client, actor):
        for path, body in [(self.url, self.envelope()), (self.control_url(), {})]:
            with self.subTest(path=path, actor=actor):
                response = client.post(path, body, format='json', HTTP_X_WORKFLOW_ACTOR=actor)
                self.assertEqual(response.status_code, 403)
                self.assertEqual(response.json()['code'], 'workflow_actor_not_supported')
                self.assertEqual(response['Cache-Control'], 'no-store')

    def test_device_rejects_every_browser_actor_even_owner_without_mutation(self):
        self.issue()
        original = self.envelope()
        self.assertEqual(self.send(original).status_code, 201)
        observations = list(Observation.objects.values())
        credentials = list(DeviceCredential.objects.values())
        for actor in [str(self.owner.pk), str(self.other.pk), self.credential['id'], str(self.source.id), '', 'invalid']:
            self.assert_header_denied(self.device, actor)
        self.assertEqual(list(Observation.objects.values()), observations)
        self.assertEqual(list(DeviceCredential.objects.values()), credentials)
        self.assertEqual(self.send(original).status_code, 200)

    def test_valid_device_without_actor_header_still_writes_and_reads_control(self):
        self.issue()
        self.assertEqual(self.send().status_code, 201)
        response = self.device.post(self.control_url(), {}, format='json')
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json()['state'], 'open')
        self.assertEqual(response.json()['source_id'], str(self.source.id))

    def test_device_with_teacher_session_cannot_use_browser_actor_header(self):
        self.issue()
        self.device.force_login(self.owner)
        self.assert_header_denied(self.device, str(self.owner.pk))
        self.assertFalse(Observation.objects.exists())
        self.assertEqual(self.send().status_code, 201)

    def test_missing_invalid_expired_revoked_tokens_remain_unauthorized(self):
        self.issue()
        valid = 'Device ' + self.token
        for authorization in ['', 'Device invalid', valid]:
            if authorization == valid:
                DeviceCredential.objects.filter(pk=self.credential['id']).update(expires_at=timezone.now()-timedelta(seconds=1))
            self.device.credentials(HTTP_AUTHORIZATION=authorization)
            for path, body in [(self.url, self.envelope()), (self.control_url(), {})]:
                response = self.device.post(path, body, format='json', HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))
                self.assertEqual(response.status_code, 401)
                self.assertEqual(response['WWW-Authenticate'], 'Device')
        DeviceCredential.objects.filter(pk=self.credential['id']).update(expires_at=timezone.now()+timedelta(minutes=10), revoked_at=timezone.now())
        response = self.device.post(self.url, self.envelope(), format='json', HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))
        self.assertEqual(response.status_code, 401)
        self.assertFalse(Observation.objects.exists())

    def test_browser_session_actor_match_mismatch_and_csrf_are_preserved(self):
        client = APIClient(enforce_csrf_checks=True)
        client.force_login(self.owner)
        response = client.get('/api/input/events/', HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))
        self.assertEqual(response.status_code, 200)
        for actor in [str(self.other.pk), '', 'invalid']:
            response = client.get('/api/input/events/', HTTP_X_WORKFLOW_ACTOR=actor)
            self.assertEqual(response.status_code, 403)
            self.assertEqual(response.json()['code'], 'actor_changed')
        response = client.post(self.base, self.request_data(), format='json', HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))
        self.assertEqual(response.status_code, 403)
        self.assertFalse(DeviceCredential.objects.exists())

    def test_actor_header_does_not_grant_foreign_teacher_access_or_anonymous_access(self):
        self.owner_client.force_authenticate(self.other)
        response = self.owner_client.post(self.base, self.request_data(), format='json', HTTP_X_WORKFLOW_ACTOR=str(self.other.pk))
        self.assertEqual(response.status_code, 404)
        self.owner_client.force_authenticate(None)
        response = self.owner_client.get('/api/input/events/', HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))
        self.assertEqual(response.status_code, 403)
        self.assertFalse(DeviceCredential.objects.exists())
