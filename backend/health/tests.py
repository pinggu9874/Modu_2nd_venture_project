from unittest.mock import patch
from django.db import OperationalError
from django.test import TestCase


class EnvironmentHealthTests(TestCase):
    def test_process_and_real_database_are_ready(self):
        self.assertEqual(self.client.get('/api/healthz/').json()['status'], 'ok')
        self.assertEqual(self.client.get('/api/readyz/').json()['status'], 'ready')

    def test_database_failure_is_not_reported_as_ready(self):
        with patch('health.views.connection.cursor', side_effect=OperationalError('private db detail')):
            result = self.client.get('/api/readyz/')
        self.assertEqual(result.status_code, 503)
        self.assertEqual(result.json(), {'status': 'not_ready', 'database': 'unavailable'})
        self.assertNotIn(b'private db detail', result.content)
        self.assertEqual(result['Cache-Control'], 'no-store')

    def test_status_does_not_allow_mutation(self):
        self.assertEqual(self.client.post('/api/readyz/').status_code, 405)

    def test_untrusted_host_rejected(self):
        self.assertEqual(self.client.get('/api/healthz/', HTTP_HOST='untrusted.example').status_code, 400)

    def test_business_api_not_claimed_implemented(self):
        self.assertEqual(self.client.get('/api/sessions/').status_code, 404)
