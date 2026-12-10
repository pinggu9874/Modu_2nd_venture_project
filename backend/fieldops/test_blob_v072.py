import hashlib
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest import mock
from django.test import SimpleTestCase, override_settings
from . import blobs


class DurableBlobTests(SimpleTestCase):
    def test_duplicate_publish_and_corrupt_existing_object(self):
        data = b'v072-synthetic-audio'
        key = hashlib.sha256(data).hexdigest()
        with tempfile.TemporaryDirectory() as root, override_settings(SAFETY_MEDIA_ROOT=root):
            with ThreadPoolExecutor(max_workers=8) as workers:
                self.assertEqual(list(workers.map(blobs.store_blob, [data] * 8)), [key] * 8)
            target = Path(root, key[:2], key)
            self.assertEqual(target.read_bytes(), data)
            target.write_bytes(b'corrupt-test-fixture')
            with self.assertRaises(OSError):
                blobs.store_blob(data)
            self.assertEqual(target.read_bytes(), b'corrupt-test-fixture')

    def test_failed_flush_and_publish_leave_no_acknowledgeable_object(self):
        with tempfile.TemporaryDirectory() as root, override_settings(SAFETY_MEDIA_ROOT=root):
            for operation in ('os.fsync', 'publish_blob'):
                with self.subTest(operation=operation), mock.patch.object(
                    blobs.os if operation == 'os.fsync' else blobs, operation.split('.')[-1], side_effect=OSError('injected failure')
                ):
                    with self.assertRaises(OSError):
                        blobs.store_blob(b'synthetic')
                    self.assertFalse(any(p.is_file() for p in Path(root).rglob('*')))
