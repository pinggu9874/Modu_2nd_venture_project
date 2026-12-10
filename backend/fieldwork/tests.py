import base64
import io
import uuid
from datetime import timedelta
from django.test import TransactionTestCase, override_settings
from django.contrib.auth import get_user_model
from django.core.management import call_command
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event
from gatherings.models import Membership, EventState
from fieldops import services as field
from fieldops.models import FieldState, FieldAction
from operations.models import SafetyCase
from . import services, sharing
from .models import WorkItem, WorkReceipt, StudentSample


def uid():
    return str(uuid.uuid4())


class FieldWorkTests(TransactionTestCase):
    def setUp(self):
        users = get_user_model()
        self.teacher = users.objects.create_user('work-teacher', password='safe-test-password')
        self.student = users.objects.create_user('work-student', password='safe-test-password')
        self.other = users.objects.create_user('work-other', password='safe-test-password')
        self.event = Event.objects.create(owner=self.teacher, name='Synthetic field work')
        self.foreign = Event.objects.create(owner=self.other, name='Other event')
        self.member = Membership.objects.create(event=self.event, user=self.student, role='student', display_name='Synthetic student')
        self.client = APIClient()
        self.client.force_authenticate(self.teacher)
        self.base = '/api/work/events/' + str(self.event.pk) + '/'

    def post(self, suffix, data, user=None, expected=200):
        actor = user or self.teacher
        self.client.force_authenticate(actor)
        result = self.client.post(self.base + suffix + '/', data, format='json', HTTP_X_WORKFLOW_ACTOR=str(actor.pk))
        self.assertEqual(result.status_code, expected, result.data)
        return result.data

    def create(self, kind='voice_command', content=None):
        if content is None:
            content = {'note': 'Explicit teacher instruction', 'evidence': [],
                'command': {'action': 'open_call', 'data': {'member_id': self.member.pk, 'message': 'Please come'}}}
        raw = {'request_id': uid(), 'action': 'create', 'data': {'kind': kind, 'content': content}}
        return self.post('commands', raw)['result'], raw

    def mutate(self, item, action, **extra):
        return self.post('commands', {'request_id': uid(), 'action': action,
            'data': {'item_id': item['id'], 'expected_revision': item['revision'], **extra}})['result']

    def start(self):
        request = field.command(self.event.pk, self.teacher, {
            'request_id': uid(), 'action': 'listen_request', 'expected_revision': 0,
            'data': {'member_id': self.member.pk, 'reason': 'Need location and sound',
                     'expires_at': (timezone.now()+timedelta(minutes=3)).isoformat()}})
        raw = {'request_id': uid(), 'action': 'start_share', 'data': {
            'target': request['request_id'], 'channels': ['audio', 'location'], 'consent': True}}
        result = self.post('share-commands', raw, self.student)
        return result['result'], raw

    def sample(self, share, sequence=1, kind='location', observed=None):
        payload = {'lat': 37.0, 'lon': 127.0, 'accuracy_m': 5}
        if kind == 'audio':
            payload = {'codec': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1,
                'pcm': base64.b64encode(bytes(2048)).decode(), 'presentation_time_us': 0,
                'origin': 'phone_microphone'}
        return {'request_id': uid(), 'session_id': share['id'], 'boot_id': uid(),
                'sequence': sequence, 'monotonic_ms': sequence*64,
                'observed_at': (observed or timezone.now()).isoformat(), 'kind': kind, 'payload': payload}

    def send(self, share, raw, **kw):
        return self.post('shares/' + share['id'] + '/samples', raw, self.student, **kw)

    def test_voice_requires_confirmation_and_exact_retry(self):
        item, raw = self.create()
        self.assertEqual(SafetyCase.objects.count(), 0)
        self.assertEqual(self.post('commands', raw)['result'], item)
        self.post('commands', {'request_id': uid(), 'action': 'execute', 'data': {
            'item_id': item['id'], 'expected_revision': 1, 'verified': True}}, expected=409)
        confirmed = self.mutate(item, 'confirm', verified=True)
        cmd = {'request_id': uid(), 'action': 'execute', 'data': {
            'item_id': item['id'], 'expected_revision': 2, 'verified': True}}
        self.post('commands', cmd)
        self.post('commands', cmd)
        self.assertEqual(SafetyCase.objects.count(), 1)
        self.assertEqual(WorkReceipt.objects.count(), 3)
        self.assertEqual(confirmed['state'], 'confirmed')

    def test_revision_clears_confirmation_and_preserves_original(self):
        item, raw = self.create()
        item = self.mutate(item, 'confirm', verified=True)
        revised = self.mutate(item, 'revise', content={**item['data'], 'note': 'Corrected target instruction'})
        self.assertEqual(revised['state'], 'proposed')
        self.assertEqual(WorkReceipt.objects.first().command, raw)
        self.post('commands', {'request_id': uid(), 'action': 'execute', 'data': {
            'item_id': item['id'], 'expected_revision': revised['revision'], 'verified': True}}, expected=409)

    def test_foreign_evidence_rejected(self):
        item, raw = self.create()
        raw['request_id'] = uid()
        raw['data']['content']['evidence'] = [{'type': 'field', 'id': uid()}]
        self.post('commands', raw, expected=404)

    def test_student_cannot_create_or_read_teacher_items(self):
        item, raw = self.create()
        raw['request_id'] = uid()
        self.post('commands', raw, self.student, expected=403)
        self.client.force_authenticate(self.student)
        self.assertEqual(self.client.get(self.base+'snapshot/').status_code, 403)

    def test_missing_actor_header_denied(self):
        self.assertEqual(self.client.post(self.base+'commands/', {}, format='json').status_code, 403)

    def test_current_authority_checked_before_retry(self):
        item, raw = self.create()
        self.teacher.is_active = False
        self.teacher.save()
        self.post('commands', raw, expected=404)

    def test_cancelled_command_cannot_execute(self):
        item, _ = self.create()
        cancelled = self.mutate(item, 'cancel', reason='Wrong request')
        self.post('commands', {'request_id': uid(), 'action': 'confirm', 'data': {
            'item_id': item['id'], 'expected_revision': cancelled['revision'], 'verified': True}}, expected=409)
        self.assertFalse(SafetyCase.objects.exists())

    def test_speaker_manual_correction_and_history(self):
        item, _ = self.create('speaker', {'note': 'Unknown voice', 'evidence': [], 'member_id': None, 'candidates': [self.member.pk]})
        self.assertEqual(item['state'], 'unidentified')
        item = self.mutate(item, 'revise', content={**item['data'], 'member_id': self.member.pk})
        item = self.mutate(item, 'confirm', verified=True)
        self.assertEqual(item['state'], 'confirmed')
        item = self.mutate(item, 'revise', content={**item['data'], 'member_id': None})
        self.assertEqual(item['state'], 'candidate')
        self.assertEqual(WorkReceipt.objects.count(), 4)

    def test_factual_and_ai_waiting_answers_are_distinct(self):
        item, _ = self.create('assistant_query', {'note': 'Current event', 'evidence': [], 'query': 'event_status'})
        self.assertEqual(item['state'], 'answered')
        self.assertEqual(item['result']['source'], 'database_facts')
        waiting, _ = self.create('assistant_query', {'note': 'What is happening?', 'evidence': [], 'query': 'natural_language'})
        self.assertEqual(waiting['state'], 'waiting_for_ai')
        answer = self.mutate(waiting, 'answer', answer='Teacher verified activity')
        self.assertEqual(answer['result']['source'], 'human_answer')

    def test_activity_confirm_execute(self):
        item, _ = self.create('activity_candidate', {'note': 'Begin moving', 'evidence': [], 'mode': 'moving'})
        item = self.mutate(item, 'confirm', verified=True)
        item = self.mutate(item, 'execute', verified=True)
        self.assertEqual(FieldState.objects.get(event=self.event).mode, 'moving')

    def test_share_requires_consent_and_own_request(self):
        share, raw = self.start()
        raw['request_id'] = uid()
        raw['data']['consent'] = False
        self.post('share-commands', raw, self.student, expected=400)
        self.post('share-commands', raw, self.teacher, expected=403)
        self.assertEqual(self.post('share-commands', {**raw, 'request_id': raw['request_id'], 'data': {**raw['data'], 'consent': True}}, self.student, expected=409)['code'], 'request_already_used')

    def test_share_response_loss_and_sample_receipt(self):
        share, raw = self.start()
        self.assertEqual(self.post('share-commands', raw, self.student)['result'], share)
        packet = self.sample(share)
        first = self.send(share, packet)
        self.assertEqual(self.send(share, packet), first)
        self.assertEqual(StudentSample.objects.count(), 1)
        self.assertEqual(first['disposition'], 'accepted')

    def test_changed_packet_and_sequence_do_not_overwrite(self):
        share, _ = self.start()
        packet = self.sample(share)
        self.send(share, packet)
        altered = {**packet, 'payload': {**packet['payload'], 'lat': 38}}
        self.send(share, altered, expected=409)
        self.send(share, {**packet, 'request_id': uid()}, expected=409)
        self.assertEqual(StudentSample.objects.get().payload['lat'], 37)

    def test_expiry_and_event_close_quarantine_late_measurements(self):
        share, _ = self.start()
        before = self.sample(share)
        EventState.objects.update_or_create(event=self.event, defaults={'ended_at': timezone.now()})
        after = self.sample(share)
        self.assertEqual(self.send(share, before)['disposition'], 'accepted')
        self.assertEqual(self.send(share, after)['disposition'], 'quarantined')
        self.client.force_authenticate(self.student)
        self.assertFalse(self.client.get(self.base+'shares/'+share['id']+'/feed/').data['allowed'])

    def test_stop_preserves_data_and_blocks_new_measurements(self):
        share, _ = self.start()
        before = self.sample(share, kind='audio')
        self.send(share, before)
        self.post('share-commands', {'request_id': uid(), 'action': 'stop_share',
            'data': {'share_id': share['id'], 'reason': 'student_stop'}}, self.student)
        self.assertEqual(self.send(share, self.sample(share))['disposition'], 'quarantined')
        self.assertEqual(StudentSample.objects.count(), 2)
        self.assertEqual(self.send(share, before)['disposition'], 'accepted')

    def test_wrong_student_cannot_send_or_read(self):
        share, _ = self.start()
        packet = self.sample(share)
        receipt = self.send(share, packet)
        self.post('shares/'+share['id']+'/samples', packet, self.other, expected=404)
        self.post('samples/'+receipt['packet_id']+'/read', {'request_id': uid()}, self.student, expected=403)

    def test_teacher_raw_read_is_audited(self):
        share, _ = self.start()
        row = self.send(share, self.sample(share, kind='audio'))
        before = WorkReceipt.objects.count()
        result = self.post('samples/'+row['packet_id']+'/read', {'request_id': uid()})
        self.assertIn('pcm', result['payload'])
        self.assertEqual(WorkReceipt.objects.count(), before+1)
        self.assertNotIn('pcm', str(WorkReceipt.objects.last().result))

    def test_revoke_stops_access_keeps_records(self):
        share, _ = self.start()
        self.send(share, self.sample(share))
        self.member.active = False
        self.member.save()
        self.send(share, self.sample(share), expected=404)
        self.assertEqual(StudentSample.objects.count(), 1)

    def test_future_measurement_quarantined_and_latest_location_excludes_it(self):
        share, _ = self.start()
        self.send(share, self.sample(share, observed=timezone.now()+timedelta(days=1)))
        self.assertEqual(sharing.latest_locations(self.event), [])
        self.send(share, self.sample(share))
        self.assertEqual(len(sharing.latest_locations(self.event)), 1)

    def test_storage_accounting_and_cap_preserves_packets(self):
        share, _ = self.start()
        self.send(share, self.sample(share))
        call_command('check_storage_usage', stdout=io.StringIO())
        with override_settings(TOTAL_STORAGE_LIMIT_BYTES=1):
            self.send(share, self.sample(share), expected=409)
        self.assertEqual(StudentSample.objects.count(), 1)
        call_command('check_storage_usage', stdout=io.StringIO())

    def test_report_pages_no_missing_duplicate_and_no_pcm(self):
        share, _ = self.start()
        self.send(share, self.sample(share, kind='audio'))
        for _ in range(4):
            self.create()
        self.client.force_authenticate(self.teacher)
        params = {'limit': 2}
        rows = []
        while True:
            response = self.client.get(self.base+'report/', params)
            self.assertEqual(response.status_code, 200, response.data)
            data = response.data
            rows.extend(data['results'])
            if data['next'] is None:
                break
            params = {'limit': 2, 'as_of': data['as_of'], **data['next']}
        expected = WorkReceipt.objects.count() + FieldAction.objects.count() + StudentSample.objects.count()
        self.assertEqual(len(rows), expected)
        self.assertEqual(len({r['key'] for r in rows}), expected)
        self.assertNotIn('"pcm"', str(rows))

    def test_recovery_unknown_is_not_success(self):
        raw = {'request_id': uid(), 'action': 'create', 'data': {}}
        self.assertEqual(self.post('recovery', raw)['state'], 'not_recorded')
        item, raw = self.create()
        self.assertEqual(self.post('recovery', raw)['result'], item)
