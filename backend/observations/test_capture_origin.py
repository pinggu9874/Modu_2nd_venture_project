from django.test import TestCase
from .models import Observation
from .test_device_auth import Setup


class CaptureOriginTests(Setup, TestCase):
    def marked(self, origin='software_fixture'):
        return self.device.post(self.url, self.envelope(), format='json', HTTP_X_INPUT_ORIGIN=origin)

    def test_fixture_can_write_development_source(self):
        self.issue(); self.assertEqual(self.marked().status_code, 201)
        self.assertEqual(Observation.objects.get().source.kind, 'development')

    def test_fixture_cannot_write_smartphone_or_glasses_source(self):
        self.issue()
        for kind in ('smartphone', 'meta_glasses'):
            self.source.kind=kind; self.source.save(update_fields=['kind'])
            self.assertEqual(self.marked().status_code, 403)
        self.assertEqual(Observation.objects.count(), 0)

    def test_unrecognized_origin_rejected(self):
        self.issue()
        for origin in ('', 'native_verified', 'SOFTWARE_FIXTURE'):
            self.assertEqual(self.marked(origin).status_code, 400)
        self.assertEqual(Observation.objects.count(), 0)

    def test_fixture_header_never_replaces_authentication(self):
        self.assertEqual(self.marked().status_code, 401)

    def test_legacy_sender_without_marker_remains_compatible(self):
        self.issue(); self.source.kind='smartphone'; self.source.save(update_fields=['kind'])
        self.assertEqual(self.send().status_code, 201)
