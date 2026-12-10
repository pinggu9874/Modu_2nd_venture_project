import json
from django.contrib.auth import get_user_model
from django.test import TestCase, Client
from django.utils import timezone
from .models import Event, Source, Observation
import uuid


class DashboardSessionTests(TestCase):
    def setUp(self):
        self.user = get_user_model().objects.create_user(username='teacher', password='Test-Only-Password!')
        self.other = get_user_model().objects.create_user(username='other', password='Test-Only-Password!')
        self.event = Event.objects.create(owner=self.user, name='own event')
        Event.objects.create(owner=self.other, name='private other event')
        self.client = Client(enforce_csrf_checks=True)
        self.csrf = self.client.get('/api/input/session/').json()['csrf_token']

    def post(self, path, data, csrf=None):
        return self.client.post('/api/input/session/' + path, json.dumps(data), content_type='application/json', HTTP_X_CSRFTOKEN=csrf or self.csrf)

    def login(self):
        result = self.post('login/', {'username': 'teacher', 'password': 'Test-Only-Password!'})
        self.assertEqual(result.status_code, 200)
        self.csrf = result.json()['csrf_token']
        return result

    def test_session_get_is_anonymous_and_not_cached(self):
        result = self.client.get('/api/input/session/')
        self.assertFalse(result.json()['authenticated'])
        self.assertIsNone(result.json()['username'])
        self.assertIn('no-store', result['Cache-Control'])

    def test_login_requires_csrf_even_for_anonymous_request(self):
        result = self.client.post('/api/input/session/login/', json.dumps({'username':'teacher','password':'Test-Only-Password!'}), content_type='application/json')
        self.assertEqual(result.status_code, 403)
        self.assertFalse(self.client.get('/api/input/session/').json()['authenticated'])

    def test_login_restores_session_and_scopes_events(self):
        old_token = self.csrf
        self.login()
        self.assertNotEqual(self.csrf, old_token)
        self.assertEqual(self.client.get('/api/input/session/').json()['username'], 'teacher')
        self.assertEqual([e['name'] for e in self.client.get('/api/input/events/').json()['results']], ['own event'])

    def test_failed_and_inactive_login_are_generic(self):
        for username in ['teacher', 'does-not-exist']:
            result = self.post('login/', {'username':username,'password':'wrong'})
            self.assertEqual(result.status_code, 403)
            self.assertEqual(result.json()['detail'], 'Check username and password')
        self.user.is_active = False
        self.user.save()
        self.assertEqual(self.post('login/', {'username':'teacher','password':'Test-Only-Password!'}).status_code, 403)

    def test_browser_origin_with_port_preserved(self):
        result = self.client.post('/api/input/session/login/', json.dumps({'username':'teacher','password':'Test-Only-Password!'}),
                                  content_type='application/json', HTTP_X_CSRFTOKEN=self.csrf,
                                  HTTP_HOST='127.0.0.1:8080', HTTP_ORIGIN='http://127.0.0.1:8080')
        self.assertEqual(result.status_code, 200)

    def test_login_invalid_format_and_methods(self):
        for data in [[], {}, {'username':'teacher','password':1}, {'username':'teacher','password':'x','is_staff':True}]:
            self.assertEqual(self.post('login/', data).status_code, 400)
        self.assertEqual(self.client.get('/api/input/session/login/').status_code, 405)
        self.assertEqual(self.client.get('/api/input/session/logout/').status_code, 405)

    def test_logout_requires_csrf_and_invalidates_session(self):
        self.login()
        self.assertEqual(self.client.post('/api/input/session/logout/', '{}', content_type='application/json').status_code, 403)
        self.assertEqual(self.post('logout/', {}).status_code, 200)
        self.assertFalse(self.client.get('/api/input/session/').json()['authenticated'])
        self.assertEqual(self.client.get('/api/input/events/').status_code, 403)

    def test_status_contains_times_and_error_but_not_raw_payload(self):
        source = Source.objects.create(event=self.event, device_label='test', kind='development', modality='location')
        now = timezone.now()
        Observation.objects.create(source=source, producer=self.user, request_id=uuid.uuid4(), fingerprint='test',
                                   observed_at=now, received_at=now, status='error', error_code='permission_denied', payload=None)
        self.login()
        row = self.client.get(f'/api/input/events/{self.event.id}/status/').json()['streams'][0]
        self.assertEqual(row['observed_at'], now.isoformat())
        self.assertEqual(row['received_at'], now.isoformat())
        self.assertEqual(row['error_code'], 'permission_denied')
        self.assertNotIn('payload', row)
