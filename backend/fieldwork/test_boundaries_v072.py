import hashlib
import uuid
import json
from django.test import TestCase
from rest_framework.test import APIClient
from fieldwork import tests as fixtures
from fieldwork.models import StudentSample, WorkReceipt
from fieldops.models import FieldAction


class WireBoundaryTests(TestCase):
    setUp = fixtures.FieldWorkTests.setUp
    start = fixtures.FieldWorkTests.start
    post = fixtures.FieldWorkTests.post
    sample = fixtures.FieldWorkTests.sample

    def test_missing_body_cannot_change_records(self):
        share, _ = self.start()
        self.client.force_authenticate(self.student)
        counts = (StudentSample.objects.count(), WorkReceipt.objects.count(), FieldAction.objects.count())
        for path in (self.base + 'shares/' + share['id'] + '/samples/', self.base + 'commands/',
                     self.base + 'share-commands/', self.base + 'recovery/',
                     f'/api/field/events/{self.event.pk}/commands/', f'/api/field/events/{self.event.pk}/recover/'):
            with self.subTest(path=path):
                response = self.client.generic('POST', path, b'', content_type='application/json',
                                               HTTP_X_WORKFLOW_ACTOR=str(self.student.pk))
                self.assertEqual(response.status_code, 400)
                self.assertEqual(response.data['code'], 'empty_body')
        self.assertEqual(counts, (StudentSample.objects.count(), WorkReceipt.objects.count(), FieldAction.objects.count()))

    def test_valid_wire_digest_and_invalid_neighbors(self):
        share, _ = self.start()
        self.client.force_authenticate(self.student)
        path = self.base + 'shares/' + share['id'] + '/samples/'
        headers = dict(content_type='application/json', HTTP_X_WORKFLOW_ACTOR=str(self.student.pk))
        for body in (b'', b' ', b'[]', b'null', b'{', b'{"x":1,"x":2}', b'[' * 200 + b']' * 200):
            response = self.client.generic('POST', path, body, **headers)
            self.assertEqual(response.status_code, 400)
        raw = json.dumps(self.sample(share), indent=2).encode()
        result = self.client.generic('POST', path, raw, **headers)
        self.assertEqual(result.status_code, 200)
        self.assertEqual(StudentSample.objects.get().wire_sha256, hashlib.sha256(raw).hexdigest())

    def test_device_only_routes_reject_wrong_principal_before_body(self):
        from django.urls import get_resolver
        from observations.device_auth import DeviceAuthentication
        normal, forced = APIClient(), APIClient()
        normal.force_login(self.teacher)
        forced.force_authenticate(self.teacher)
        seen = set()
        for pattern in get_resolver().url_patterns:
            cls = getattr(getattr(pattern, 'callback', None), 'cls', None)
            if not cls or DeviceAuthentication not in cls.authentication_classes:
                continue
            path = '/' + str(pattern.pattern).replace('<uuid:event_id>', str(self.event.pk)).replace('<uuid:source_id>', str(uuid.uuid4()))
            for method in ('get','post'):
                if hasattr(cls, method):
                    seen.add(cls.__name__)
                    self.assertEqual(normal.generic(method.upper(), path).status_code, 401)
                    self.assertEqual(forced.generic(method.upper(), path).status_code, 403)
        self.assertEqual(seen, {'DeviceObservations','VerifyCleanup','DevicePacketBatch','DevicePackets','DeviceFeed','DeviceControl','DeviceMedia','StartStorage','DeviceCases78','DeviceQuery79','DeviceTeacherOffline80'})
