import uuid
from concurrent.futures import ThreadPoolExecutor

from django.contrib.auth import get_user_model
from django.db import close_old_connections, connection
from django.test import TestCase, TransactionTestCase
from rest_framework.test import APIClient

from .models import Event, Source


def body():
    return {'request_id': str(uuid.uuid4()), 'device_label': 'Mock video', 'kind': 'development', 'modality': 'video'}


class SourceRegistrationTests(TestCase):
    def setUp(self):
        self.owner = get_user_model().objects.create_user(username='source-owner')
        self.event = Event.objects.create(owner=self.owner, name='source test')
        self.url = f'/api/input/events/{self.event.id}/sources/'
        self.client = APIClient()
        self.client.force_login(self.owner)

    def test_retry_preserves_identity_and_creation_time(self):
        value = body()
        first = self.client.post(self.url, value, format='json')
        retry = self.client.post(self.url, value, format='json')
        self.assertEqual((first.status_code, retry.status_code), (201, 200))
        self.assertEqual(first.json(), retry.json())
        self.assertEqual(Source.objects.count(), 1)

    def test_changed_fields_conflict(self):
        value = body()
        self.client.post(self.url, value, format='json')
        for field, changed in [('device_label', 'different'), ('kind', 'smartphone'), ('modality', 'audio'), ('subject_ref', 'fixture-2')]:
            with self.subTest(field=field):
                response = self.client.post(self.url, dict(value, **{field: changed}), format='json')
                self.assertEqual(response.status_code, 409)
        self.assertEqual(Source.objects.count(), 1)

    def test_disabled_source_replay_returns_current_state(self):
        value = body()
        self.client.post(self.url, value, format='json')
        Source.objects.update(enabled=False)
        response = self.client.post(self.url, value, format='json')
        self.assertEqual(response.status_code, 200)
        self.assertFalse(response.json()['enabled'])

    def test_capacity_replay_precedes_limit(self):
        value = body()
        self.client.post(self.url, value, format='json')
        Source.objects.bulk_create([Source(event=self.event, device_label=str(i), kind='development', modality='video') for i in range(99)])
        self.assertEqual(self.client.post(self.url, value, format='json').status_code, 200)
        self.assertEqual(self.client.post(self.url, body(), format='json').status_code, 400)
        self.assertEqual(Source.objects.count(), 100)

    def test_scope_and_unauthenticated(self):
        other = get_user_model().objects.create_user(username='other-source-owner')
        self.client.force_login(other)
        self.assertEqual(self.client.post(self.url, body(), format='json').status_code, 404)
        self.client.logout()
        self.assertEqual(self.client.post(self.url, body(), format='json').status_code, 403)
        self.assertFalse(Source.objects.exists())

    def test_csrf_required(self):
        client = APIClient(enforce_csrf_checks=True)
        client.force_login(self.owner)
        self.assertEqual(client.post(self.url, body(), format='json').status_code, 403)
        self.assertFalse(Source.objects.exists())

    def test_legacy_requests_remain_supported(self):
        value = body()
        del value['request_id']
        for _ in range(2):
            self.assertEqual(self.client.post(self.url, value, format='json').status_code, 201)
        self.assertEqual(Source.objects.filter(creation_request_id=None).count(), 2)

    def test_invalid_and_unknown_fields_rejected(self):
        for overrides in [{'request_id': None}, {'request_id': 'bad'}, {'kind': 'unknown'}, {'device_label': ' '}, {'enabled': True}]:
            self.assertEqual(self.client.post(self.url, dict(body(), **overrides), format='json').status_code, 400)
        self.assertFalse(Source.objects.exists())

    def test_same_request_can_be_used_in_distinct_owned_events(self):
        value = body()
        self.client.post(self.url, value, format='json')
        other = Event.objects.create(owner=self.owner, name='second')
        self.assertEqual(self.client.post(f'/api/input/events/{other.id}/sources/', value, format='json').status_code, 201)
        self.assertEqual(Source.objects.count(), 2)


class SourceRegistrationConcurrencyTests(TransactionTestCase):
    def test_concurrent_retries_and_reopen(self):
        self.assertEqual(connection.vendor, 'postgresql')
        owner = get_user_model().objects.create_user(username='source-concurrent')
        event = Event.objects.create(owner=owner, name='concurrent source')
        value = body()
        url = f'/api/input/events/{event.id}/sources/'

        def worker():
            close_old_connections()
            try:
                client = APIClient()
                client.force_authenticate(user=get_user_model().objects.get(pk=owner.pk))
                response = client.post(url, value, format='json')
                return response.status_code, response.json()['id']
            finally:
                connection.close()

        with ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(lambda _: worker(), range(4)))
        self.assertEqual(sorted(x[0] for x in results), [200, 200, 200, 201])
        self.assertEqual(len({x[1] for x in results}), 1)
        connection.close()
        self.assertEqual(Source.objects.count(), 1)
