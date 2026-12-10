import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import timedelta, timezone as dt_timezone
from unittest.mock import patch
from io import StringIO

from django.contrib.auth import get_user_model
from django.db import close_old_connections, connection
from django.core.management import call_command
from django.test import TestCase, TransactionTestCase
from django.utils import timezone
from rest_framework.test import APIClient

from .models import Event, Source, Observation
from .serializers import ObservationInput
from .services import ingest


def envelope(**overrides):
    value = {'schema_version': '1.0', 'request_id': str(uuid.uuid4()),
             'observed_at': timezone.now().isoformat(), 'status': 'observed',
             'payload': {'latitude': 37.5, 'longitude': 127.0, 'accuracy_m': 8.0}}
    value.update(overrides)
    return value


class InputAPITests(TestCase):
    def setUp(self):
        self.owner = get_user_model().objects.create_user(username='owner', is_staff=True)
        self.other = get_user_model().objects.create_user(username='other', is_staff=True)
        self.student = get_user_model().objects.create_user(username='student')
        self.client = APIClient()
        self.client.force_login(self.owner)
        self.event = Event.objects.create(owner=self.owner, name='Fictional input test')
        self.source = Source.objects.create(event=self.event, device_label='test S21', kind='development', modality='location')
        self.base = f'/api/input/events/{self.event.id}/'
        self.source_url = self.base + f'sources/{self.source.id}/'
        self.url = self.source_url + 'observations/'

    def send(self, data=None, expected=201):
        result = self.client.post(self.url, envelope() if data is None else data, format='json')
        self.assertEqual(result.status_code, expected, result.content)
        return result.json()

    def snapshot(self):
        return self.client.get(self.base + 'status/').json()

    def test_store_roundtrip_with_server_received_time(self):
        value = self.send()
        self.assertEqual(Observation.objects.count(), 1)
        row = Observation.objects.get()
        self.assertEqual(row.producer, self.owner)
        self.assertEqual(value['event_id'], str(self.event.id))
        self.assertEqual(value['source']['kind'], 'development')
        self.assertIsNone(value['source_confidence'])
        self.assertEqual(value['assessment']['input_state'], 'available')
        self.assertEqual(value['assessment']['risk_state'], 'unknown')
        self.assertEqual(self.client.get(self.url + value['id'] + '/').json()['payload'], value['payload'])

    def test_no_input_and_no_sources_are_explicit(self):
        s = self.snapshot()['streams'][0]
        self.assertIsNone(s['latest_observation_id'])
        self.assertIn('no_observation', s['assessment']['reasons'])
        empty = Event.objects.create(owner=self.owner, name='empty')
        self.assertEqual(self.client.get(f'/api/input/events/{empty.id}/status/').json()['configuration_state'], 'no_sources_registered')

    def test_freshness_recomputed_without_new_writes(self):
        now = timezone.now()
        with patch('observations.services.timezone.now', return_value=now):
            value = self.send(envelope(observed_at=now.isoformat()))
        with patch('observations.views.timezone.now', return_value=now + timedelta(seconds=120)):
            self.assertEqual(self.snapshot()['streams'][0]['assessment']['input_state'], 'available')
        with patch('observations.views.timezone.now', return_value=now + timedelta(seconds=121)):
            self.assertIn('stale', self.snapshot()['streams'][0]['assessment']['reasons'])
            self.assertIn('stale', self.client.get(self.url + value['id'] + '/').json()['assessment']['reasons'])

    def test_late_old_input_conservatively_replaces_recent_status(self):
        self.send()
        older = self.send(envelope(observed_at=(timezone.now() - timedelta(minutes=10)).isoformat()))
        state = self.snapshot()['streams'][0]
        self.assertEqual(state['latest_observation_id'], older['id'])
        self.assertIn('stale', state['assessment']['reasons'])

    def test_future_clock_skew_stays_invalid_after_time_passes(self):
        now = timezone.now()
        with patch('observations.services.timezone.now', return_value=now):
            self.send(envelope(observed_at=(now + timedelta(seconds=60)).isoformat()))
        with patch('observations.views.timezone.now', return_value=now + timedelta(seconds=60)):
            self.assertIn('clock_skew', self.snapshot()['streams'][0]['assessment']['reasons'])

    def test_small_future_tolerance(self):
        now = timezone.now()
        with patch('observations.services.timezone.now', return_value=now):
            x = self.send(envelope(observed_at=(now + timedelta(seconds=5)).isoformat()))
        self.assertEqual(x['assessment']['input_state'], 'available')
        self.assertEqual(x['assessment']['age_seconds'], 0)

    def test_null_timestamp_remains_unknown(self):
        x = self.send(envelope(observed_at=None))
        self.assertIn('unknown_observation_time', x['assessment']['reasons'])
        self.assertIsNone(x['observed_at'])

    def test_missing_and_error_do_not_reuse_old_success(self):
        self.send()
        for state, error in [('missing', ''), ('error', 'permission_denied')]:
            with self.subTest(state=state):
                x = self.send(envelope(status=state, error_code=error, payload=None))
                self.assertEqual(self.snapshot()['streams'][0]['latest_observation_id'], x['id'])
                self.assertEqual(x['assessment']['input_state'], 'unavailable')

    def test_identical_server_clock_orders_new_error_after_success(self):
        now=timezone.now()
        with patch('observations.services.timezone.now',return_value=now):
            first=self.send()
            second=self.send(envelope(status='error',error_code='permission_denied',payload=None))
        self.assertGreater(second['received_at'],first['received_at'])
        self.assertEqual(self.snapshot()['streams'][0]['latest_observation_id'],second['id'])
        self.assertIn('input_error',self.snapshot()['streams'][0]['assessment']['reasons'])

    def test_backwards_server_clock_keeps_stream_order_and_wall_clock_skew_check(self):
        now=timezone.now()
        with patch('observations.services.timezone.now',return_value=now):first=self.send()
        with patch('observations.services.timezone.now',return_value=now-timedelta(seconds=30)):
            second=self.send(envelope(observed_at=now.isoformat()))
        self.assertGreater(second['received_at'],first['received_at'])
        self.assertEqual(self.snapshot()['streams'][0]['latest_observation_id'],second['id'])
        self.assertIn('clock_skew',second['assessment']['reasons'])

    def test_media_metadata_not_claimed_available(self):
        for modality in ['audio', 'video']:
            with self.subTest(modality=modality):
                self.source.modality = modality
                self.source.save()
                x = self.send(envelope(payload={'artifact_id': str(uuid.uuid4()), 'duration_ms': 1000}))
                self.assertIn('media_not_verified', x['assessment']['reasons'])

    def test_confidence_is_nullable_and_never_safety_score(self):
        for score in [None, 0, 0.5, 1]:
            with self.subTest(score=score):
                x = self.send(envelope(source_confidence=score))
                self.assertEqual(x['source_confidence'], score)
                self.assertEqual(x['assessment']['risk_state'], 'unknown')

    def test_invalid_confidence_rejected(self):
        for score in [-0.1, 1.01, True, 'NaN', 'Infinity']:
            with self.subTest(score=score):
                self.send(envelope(source_confidence=score), 400)
        self.assertEqual(Observation.objects.count(), 0)

    def test_invalid_payloads_rejected(self):
        for payload in [None, {}, [], {'latitude': 91, 'longitude': 0, 'accuracy_m': 1},
                        {'latitude': 0, 'longitude': -181, 'accuracy_m': 1},
                        {'latitude': 0, 'longitude': 0, 'accuracy_m': -1},
                        {'latitude': 'NaN', 'longitude': 0, 'accuracy_m': 1},
                        {'latitude': True, 'longitude': 0, 'accuracy_m': 1},
                        {'latitude': 0, 'longitude': 0, 'accuracy_m': 1, 'student_name': 'reject'}]:
            with self.subTest(payload=payload):
                self.send(envelope(payload=payload), 400)

    def test_status_payload_consistency(self):
        cases = [envelope(status='missing'), envelope(status='error', payload=None),
                 envelope(error_code='unknown'), envelope(status='missing', payload=None, source_confidence=1)]
        for case in cases:
            with self.subTest(case=case):
                self.send(case, 400)

    def test_naive_invalid_timestamps_and_schema_rejected(self):
        for timestamp in ['2026-10-22T12:00:00', 'not-a-date', '', 123]:
            with self.subTest(timestamp=timestamp):
                self.send(envelope(observed_at=timestamp), 400)
        self.send(envelope(schema_version='2.0'), 400)
        self.send(envelope(request_id='not-uuid'), 400)
        self.send(envelope(status='safe'), 400)

    def test_unknown_fields_cannot_spoof_source_or_server_time(self):
        for name in ['event_id', 'source_id', 'received_at', 'producer', 'risk_state', 'raw_audio']:
            with self.subTest(name=name):
                self.send(envelope(**{name: 'spoof'}), 400)

    def test_identical_retry_does_not_duplicate_or_refresh_timestamp(self):
        data = envelope()
        first = self.send(data)
        again = self.send(data, 200)
        self.assertEqual(first['id'], again['id'])
        self.assertEqual(first['received_at'], again['received_at'])
        self.assertFalse(again['created'])
        self.assertEqual(Observation.objects.count(), 1)

    def test_retry_same_instant_different_timezone_is_same(self):
        now = timezone.now()
        data = envelope(observed_at=now.isoformat())
        first = self.send(data)
        data['observed_at'] = now.astimezone(dt_timezone(timedelta(hours=9))).isoformat()
        self.assertEqual(self.send(data, 200)['id'], first['id'])

    def test_conflicting_retry_returns_409_preserves_original(self):
        data = envelope()
        self.send(data)
        data['payload']['latitude'] = 38
        self.send(data, 409)
        self.assertEqual(Observation.objects.get().payload['latitude'], 37.5)

    def test_replaying_older_id_does_not_hide_new_error(self):
        first = envelope()
        self.send(first)
        error = self.send(envelope(status='error', payload=None, error_code='disconnected'))
        self.send(first, 200)
        self.assertEqual(self.snapshot()['streams'][0]['latest_observation_id'], error['id'])

    def test_disabled_source_blocks_new_records_and_marks_existing_unavailable(self):
        data = envelope()
        self.send(data)
        self.assertEqual(self.client.patch(self.source_url, {'enabled': False}, format='json').status_code, 200)
        self.send(expected=409)
        self.send(data, 200)
        self.assertIn('source_disabled', self.snapshot()['streams'][0]['assessment']['reasons'])
        self.client.patch(self.source_url, {'enabled': True}, format='json')
        self.send()

    def test_anonymous_and_other_owner_cannot_read_or_write(self):
        self.client.logout()
        self.assertEqual(self.client.get(self.url).status_code, 403)
        self.send(expected=403)
        self.client.force_login(self.other)
        for url in [self.url, self.base + 'status/', self.base + 'sources/']:
            self.assertEqual(self.client.get(url).status_code, 404)
        self.send(expected=404)
        self.assertEqual(self.client.patch(self.source_url, {'enabled': False}, format='json').status_code, 404)
        self.assertEqual(self.client.get('/api/input/events/').json()['results'], [])

    def test_event_source_crosslink_rejected(self):
        event = Event.objects.create(owner=self.owner, name='other event')
        wrong = f'/api/input/events/{event.id}/sources/{self.source.id}/observations/'
        self.assertEqual(self.client.post(wrong, envelope(), format='json').status_code, 404)

    def test_csrf_is_enforced_for_real_session_writes(self):
        strict = APIClient(enforce_csrf_checks=True)
        strict.force_login(self.owner)
        self.assertEqual(strict.post(self.url, envelope(), format='json').status_code, 403)

    def test_provisioning_requires_staff_but_not_global_read_access(self):
        self.client.force_login(self.student)
        self.assertEqual(self.client.post('/api/input/events/', {'name': 'test'}, format='json').status_code, 403)
        self.client.force_login(self.owner)
        event = self.client.post('/api/input/events/', {'name': 'new'}, format='json')
        self.assertEqual(event.status_code, 201)
        source = self.client.post(self.base + 'sources/', {'device_label': 'teacher stream', 'kind': 'meta_glasses', 'modality': 'audio'}, format='json')
        self.assertEqual(source.status_code, 201)
        self.assertEqual(source.json()['identity_assurance'], 'registered_not_attested')
        self.assertEqual(self.client.post(self.base + 'sources/', {'device_label': 'bad', 'kind': 'unknown', 'modality': 'audio'}, format='json').status_code, 400)

    def test_history_bounded_and_immutable(self):
        first = self.send()
        self.send()
        response = self.client.get(self.url + '?limit=1')
        self.assertEqual(len(response.json()['results']), 1)
        self.assertEqual(response.json()['next_offset'], 1)
        self.assertEqual(response['Cache-Control'], 'no-store')
        self.assertEqual(len(self.client.get(self.url + '?limit=1&offset=1').json()['results']), 1)
        for query in ['limit=0', 'limit=101', 'offset=-1', 'offset=10001', 'limit=x']:
            self.assertEqual(self.client.get(self.url + '?' + query).status_code, 400)
        self.assertEqual(self.client.patch(self.url + first['id'] + '/', {}, format='json').status_code, 405)
        self.assertEqual(self.client.delete(self.url + first['id'] + '/').status_code, 405)

    def test_raw_media_paths_and_extra_metadata_rejected(self):
        self.source.modality = 'audio'
        self.source.save()
        for payload in [{'artifact_id': 'https://example.com/audio', 'duration_ms': 100},
                        {'artifact_id': str(uuid.uuid4()), 'duration_ms': 100, 'base64': 'AAAA'},
                        {'artifact_id': str(uuid.uuid4()), 'duration_ms': 60001}]:
            self.send(envelope(payload=payload), 400)

    def test_malformed_non_object_and_non_json_request(self):
        self.assertEqual(self.client.post(self.url, '{', content_type='application/json').status_code, 400)
        self.assertEqual(self.client.post(self.url, [], format='json').status_code, 400)
        self.assertEqual(self.client.post(self.url, 'payload', content_type='text/plain').status_code, 415)

    def test_payload_size_bound(self):
        import json
        # Valid JSON plus whitespace: must reject size, not merely invalid syntax.
        self.assertEqual(self.client.post(self.url, json.dumps(envelope()) + ' ' * 33000, content_type='application/json').status_code, 400)
        self.assertEqual(Observation.objects.count(), 0)

    def test_source_count_is_bounded(self):
        Source.objects.bulk_create([Source(event=self.event, device_label=str(n), kind='development', modality='location') for n in range(99)])
        self.assertEqual(self.client.post(self.base + 'sources/', {'device_label': 'overflow', 'kind': 'development', 'modality': 'audio'}, format='json').status_code, 400)

    def test_detail_cannot_cross_source_or_owner(self):
        value = self.send()
        source = Source.objects.create(event=self.event, device_label='another', kind='development', modality='location')
        url = self.base + f'sources/{source.id}/observations/{value["id"]}/'
        self.assertEqual(self.client.get(url).status_code, 404)
        self.client.force_login(self.other)
        self.assertEqual(self.client.get(self.url + value['id'] + '/').status_code, 404)

    def test_demo_can_be_read_without_rewriting_observations(self):
        import json
        from observations.management.commands.input_demo import DEMO_USER
        output = StringIO()
        call_command('input_demo', write=True, stdout=output)
        first = json.loads(output.getvalue())
        self.assertEqual(first['observation_count'], 8)
        self.assertEqual(len(first['streams']), 9)
        output = StringIO()
        call_command('input_demo', stdout=output)
        second = json.loads(output.getvalue())
        self.assertEqual(first['observation_count'], second['observation_count'])
        self.assertEqual([x['observation_id'] for x in first['streams']], [x['observation_id'] for x in second['streams']])
        self.assertFalse(get_user_model().objects.get(username=DEMO_USER).has_usable_password())


class InputConcurrencyTests(TransactionTestCase):
    def test_concurrent_retries_and_connection_reopen(self):
        self.assertEqual(connection.vendor, 'postgresql', 'Run against the real PostgreSQL test database.')
        owner = get_user_model().objects.create_user(username='concurrent-owner')
        event = Event.objects.create(owner=owner, name='concurrent test')
        source = Source.objects.create(event=event, kind='development', modality='location', device_label='fixture')
        serializer = ObservationInput(data=envelope(), context={'source': source})
        serializer.is_valid(raise_exception=True)
        data = serializer.validated_data

        def worker():
            close_old_connections()
            try:
                row, created = ingest(source.id, get_user_model().objects.get(pk=owner.pk), data)
                return str(row.id), created
            finally:
                connection.close()

        with ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(lambda _: worker(), range(4)))
        self.assertEqual(len({r[0] for r in results}), 1)
        self.assertEqual(sum(r[1] for r in results), 1)
        connection.close()
        self.assertEqual(Observation.objects.count(), 1)
        self.assertEqual(Observation.objects.get().payload['accuracy_m'], 8.0)
