import copy
import json
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import timedelta
from unittest.mock import patch
from django.contrib.auth import get_user_model
from django.db import connection, close_old_connections, transaction
from django.test import TestCase, TransactionTestCase, Client
from django.utils import timezone
from rest_framework.test import APIClient
from rest_framework.exceptions import APIException
from gatherings.models import EventState
from .models import Event, Source, DeviceCredential, DeviceCommandReceipt
from .device_commands import execute, recover, digest
from .device_auth import issue_credential


class Setup:
    def setUp(self):
        self.owner = get_user_model().objects.create_user(username='v045-owner')
        self.other = get_user_model().objects.create_user(username='v045-other')
        self.event = Event.objects.create(owner=self.owner, name='synthetic v045')
        self.source = Source.objects.create(event=self.event, device_label='synthetic', kind='development', modality='video')
        self.client = APIClient()
        self.client.force_authenticate(self.owner)
        self.client.credentials(HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))
        self.base = f'/api/input/events/{self.event.pk}/sources/{self.source.pk}/credentials/'
        self.lookup = f'/api/input/events/{self.event.pk}/device-command-recovery/'

    def issue(self, **kw):
        return {'request_id': str(uuid.uuid4()), 'label': '  합성 😀  ', 'ttl_minutes': 60, **kw}

    def creation(self, **kw):
        return {'request_id': str(uuid.uuid4()), 'device_label': '  합성 새 출처 😀  ', 'kind': 'development', 'modality': 'video', **kw}

    def query(self, command, kind='issue', source_id='default', target_id=None):
        return {'kind': kind, 'source_id': str(self.source.pk) if source_id == 'default' else source_id,
                'target_id': str(target_id) if target_id else None, 'command': command}

    def post(self, command):
        response = self.client.post(self.base, command, format='json')
        self.assertEqual(response.status_code, 201)
        return response.json()

    def check(self, query):
        r = self.client.post(self.lookup, query, format='json')
        self.assertEqual(r.status_code, 200)
        self.assertNotIn('token', r.json())
        return r.json()


class DeviceCommandTests(Setup, TestCase):
    def test_issue_exact_receipt_token_returned_only_once(self):
        command = self.issue(); result = self.post(command)
        proof = result['confirmation']
        self.assertEqual(proof['command_digest'], digest(command))
        self.assertEqual(proof['actor_id'], self.owner.pk)
        self.assertEqual(proof['source_id'], str(self.source.pk))
        self.assertEqual(proof['event_id'], str(self.event.pk))
        self.assertEqual(proof['kind'], 'issue'); self.assertIsNone(proof['target_id'])
        self.assertEqual(proof['result_credential_id'], result['credential']['id'])
        retry = self.client.post(self.base, command, format='json').json()
        self.assertIsNone(retry['token']); self.assertFalse(retry['created'])
        self.assertEqual(result['confirmation'], retry['confirmation'])
        query = self.check(self.query(command))
        self.assertEqual(query['confirmation'], proof)
        self.assertNotIn(result['token'], str(list(DeviceCommandReceipt.objects.values())))
        self.assertEqual(DeviceCredential.objects.count(), 1)

    def test_rotate_preserves_target_and_replay_never_rotates_again(self):
        first = self.post(self.issue()); target = first['credential']['id']; command = self.issue()
        url = self.base + target + '/rotate/'
        r = self.client.post(url, command, format='json')
        self.assertEqual(r.status_code, 201); result = r.json()
        self.assertEqual(result['confirmation']['target_id'], target)
        self.assertEqual(result['confirmation']['kind'], 'rotate')
        self.assertIsNotNone(DeviceCredential.objects.get(pk=target).revoked_at)
        self.assertEqual(self.check(self.query(command, 'rotate', target_id=target))['confirmation'], result['confirmation'])
        retry = self.client.post(url, command, format='json').json()
        self.assertIsNone(retry['token']); self.assertEqual(DeviceCredential.objects.count(), 2)

    def test_revoke_uuid_exact_reason_and_idempotence(self):
        target = self.post(self.issue())['credential']['id']
        command = {'request_id': str(uuid.uuid4()), 'reason': '  분실 😀  '}
        url = self.base + target + '/revoke/'
        result = self.client.post(url, command, format='json').json()
        self.assertEqual(result['state'], 'committed')
        self.assertEqual(result['confirmation']['target_id'], target)
        self.assertEqual(result['confirmation']['command_digest'], digest(command))
        self.assertEqual(self.check(self.query(command, 'revoke', target_id=target))['confirmation'], result['confirmation'])
        changed = {**command, 'reason': command['reason'].strip()}
        self.assertEqual(self.client.post(url, changed, format='json').status_code, 409)
        self.assertEqual(DeviceCredential.objects.get(pk=target).revoke_reason, command['reason'].strip())

    def test_create_response_replay_stable_and_query_exact(self):
        command = self.creation(); url = f'/api/input/events/{self.event.pk}/sources/'
        first = self.client.post(url, command, format='json')
        retry = self.client.post(url, command, format='json')
        self.assertEqual(first.status_code, 201); self.assertEqual(first.json(), retry.json())
        data = self.check(self.query(command, 'create', None))
        self.assertIsNone(data['confirmation']['source_id'])
        self.assertEqual(data['confirmation']['result_source_id'], first.json()['id'])
        self.assertIsNone(data['confirmation']['result_credential_id'])
        self.assertEqual(data['confirmation']['command_digest'], digest(command))

    def test_raw_whitespace_changed_conflicts_even_when_normalized_same(self):
        command = self.issue(); self.post(command)
        changed = {**command, 'label': command['label'].strip()}
        self.assertEqual(self.client.post(self.base, changed, format='json').status_code, 409)
        self.assertEqual(self.client.post(self.lookup, self.query(changed), format='json').status_code, 409)

    def test_omitted_default_is_not_exact_same_command(self):
        command = self.issue(); del command['ttl_minutes']; self.post(command)
        self.assertEqual(self.client.post(self.base, {**command, 'ttl_minutes': 60}, format='json').status_code, 409)

    def test_same_uuid_cross_kind_rejected(self):
        command = self.issue(); result = self.post(command)
        revoke = {'request_id': command['request_id'], 'reason': 'must not cross kind'}
        url = self.base + result['credential']['id'] + '/revoke/'
        self.assertEqual(self.client.post(url, revoke, format='json').status_code, 409)
        self.assertIsNone(DeviceCredential.objects.get().revoked_at)

    def test_same_uuid_cross_source_rejected(self):
        command = self.issue(); self.post(command)
        source = Source.objects.create(event=self.event, device_label='other', kind='development', modality='audio')
        self.assertEqual(self.client.post(self.base.replace(str(self.source.pk), str(source.pk)), command, format='json').status_code, 409)
        self.assertEqual(DeviceCredential.objects.count(), 1)

    def test_target_binding_rejected(self):
        target = self.post(self.issue())['credential']['id']; command = self.issue()
        result, _ = execute(self.event.pk, self.owner, 'rotate', command, self.source.pk, target)
        different = result['credential']['id']
        self.assertEqual(self.client.post(self.lookup, self.query(command, 'rotate', target_id=different), format='json').status_code, 409)

    def test_not_recorded_lookup_does_not_write(self):
        before = (Source.objects.count(), DeviceCredential.objects.count(), DeviceCommandReceipt.objects.count())
        command = self.issue(); result = self.check(self.query(command))
        self.assertEqual(result['state'], 'not_recorded'); self.assertTrue(result['retry_allowed'])
        self.assertIsNone(result['confirmation']); self.assertIsNone(result['committed_at'])
        self.assertEqual(result['query_confirmation']['command_digest'], digest(command))
        self.assertEqual(before, (Source.objects.count(), DeviceCredential.objects.count(), DeviceCommandReceipt.objects.count()))

    def test_legacy_issue_remains_unverifiable_and_unmodified(self):
        command = self.issue(); row, token, _ = issue_credential(self.source.pk, self.owner, command)
        old = DeviceCredential.objects.filter(pk=row.pk).values().get()
        result = self.check(self.query(command))
        self.assertEqual(result['state'], 'legacy_unverifiable'); self.assertFalse(result['retry_allowed'])
        replay = self.client.post(self.base, command, format='json').json()
        self.assertEqual(replay['state'], 'legacy_unverifiable'); self.assertIsNone(replay['token'])
        self.assertEqual(DeviceCommandReceipt.objects.count(), 0)
        self.assertEqual(DeviceCredential.objects.filter(pk=row.pk).values().get(), old)
        self.assertNotIn(token, str(result))

    def test_legacy_create_not_backfilled(self):
        command = self.creation()
        row = Source.objects.create(event=self.event, creation_request_id=command['request_id'], device_label=command['device_label'].strip(), kind='development', modality='video')
        result = self.check(self.query(command, 'create', None))
        self.assertEqual(result['state'], 'legacy_unverifiable')
        replay = self.client.post(f'/api/input/events/{self.event.pk}/sources/', command, format='json')
        self.assertEqual(replay.status_code, 200); self.assertEqual(replay.json()['id'], str(row.pk))
        self.assertEqual(DeviceCommandReceipt.objects.count(), 0)

    def test_closed_event_committed_receipt_still_confirms(self):
        command = self.issue(); first = self.post(command)
        EventState.objects.create(event=self.event, ended_at=timezone.now(), closure_snapshot={'kept': True})
        result = self.check(self.query(command)); self.assertEqual(result['state'], 'committed')
        self.assertEqual(result['confirmation'], first['confirmation'])
        retry = self.client.post(self.base, command, format='json')
        self.assertEqual(retry.status_code, 200); self.assertIsNone(retry.json()['token'])
        self.assertEqual(EventState.objects.get().closure_snapshot, {'kept': True})

    def test_closed_event_blocks_new_create_issue_rotate_but_revoke_allowed(self):
        target = self.post(self.issue())['credential']['id']
        EventState.objects.create(event=self.event, ended_at=timezone.now())
        actions = [('create', self.creation(), None, None, f'/api/input/events/{self.event.pk}/sources/'),
                   ('issue', self.issue(), str(self.source.pk), None, self.base),
                   ('rotate', self.issue(), str(self.source.pk), target, self.base + target + '/rotate/')]
        for kind, command, sid, tid, url in actions:
            with self.subTest(kind=kind):
                result = self.check(self.query(command, kind, sid, tid))
                self.assertFalse(result['retry_allowed']); self.assertEqual(result['reason'], 'event_closed')
                self.assertEqual(self.client.post(url, command, format='json').status_code, 409)
        revoke = {'request_id': str(uuid.uuid4()), 'reason': 'closed revoke'}
        self.assertEqual(self.client.post(self.base + target + '/revoke/', revoke, format='json').status_code, 200)

    def test_disabled_source_confirms_old_blocks_new(self):
        command = self.issue(); self.post(command); self.source.enabled = False; self.source.save()
        self.assertEqual(self.check(self.query(command))['state'], 'committed')
        q = self.check(self.query(self.issue())); self.assertEqual(q['reason'], 'source_disabled'); self.assertFalse(q['retry_allowed'])

    def test_expired_or_revoked_result_does_not_erase_receipt(self):
        command = self.issue(); self.post(command)
        DeviceCredential.objects.update(expires_at=timezone.now()-timedelta(days=1), revoked_at=timezone.now())
        self.assertEqual(self.check(self.query(command))['state'], 'committed')
        self.assertEqual(DeviceCommandReceipt.objects.count(), 1)

    def test_owner_transfer_old_owner_denied_new_owner_cannot_claim_old_receipt(self):
        command = self.issue(); self.post(command)
        self.event.owner = self.other; self.event.save()
        self.assertEqual(self.client.post(self.lookup, self.query(command), format='json').status_code, 404)
        self.client.force_authenticate(self.other); self.client.credentials(HTTP_X_WORKFLOW_ACTOR=str(self.other.pk))
        self.assertEqual(self.client.post(self.lookup, self.query(command), format='json').status_code, 409)
        self.assertEqual(DeviceCommandReceipt.objects.get().actor_id, self.owner.pk)

    def test_fresh_active_state_checked_not_only_authenticated_object(self):
        get_user_model().objects.filter(pk=self.owner.pk).update(is_active=False)
        self.assertEqual(self.client.post(self.lookup, self.query(self.issue()), format='json').status_code, 404)
        self.assertEqual(self.client.post(self.base, self.issue(), format='json').status_code, 404)

    def test_malformed_kind_values_return_400_not_500(self):
        for kind in [[], {}, None, 42, True, 'unknown']:
            with self.subTest(kind=kind):
                self.assertEqual(self.client.post(self.lookup, self.query(self.issue(), kind), format='json').status_code, 400)

    def test_extra_secret_fields_rejected_not_saved_or_reflected(self):
        command = self.issue(token='not-a-real-token')
        r = self.client.post(self.base, command, format='json')
        self.assertEqual(r.status_code, 400); self.assertNotIn('not-a-real-token', str(r.data))
        self.assertEqual(DeviceCommandReceipt.objects.count(), 0)

    def test_wrong_scopes_and_query_fields_rejected(self):
        for q in [self.query(self.creation(), 'create'), self.query(self.issue(), 'issue', None),
                  self.query(self.issue(), 'rotate'), {**self.query(self.issue()), 'token': 'never'}]:
            with self.subTest(q=q):
                self.assertEqual(self.client.post(self.lookup, q, format='json').status_code, 400)

    def test_invalid_uuid_coercion_and_ttl_types_rejected(self):
        for delta in [{'request_id': str(uuid.uuid4()).upper()}, {'request_id': None}, {'ttl_minutes': True}, {'ttl_minutes': '60'}, {'label': 3}]:
            with self.subTest(delta=delta):
                self.assertEqual(self.client.post(self.base, self.issue(**delta), format='json').status_code, 400)

    def test_invalid_text_does_not_mutate(self):
        for label in ['nul\0value', 'surrogate\ud800']:
            r = self.client.post(self.base, json.dumps(self.issue(label=label)), content_type='application/json')
            self.assertEqual(r.status_code, 400)
        self.assertEqual(DeviceCredential.objects.count(), 0); self.assertEqual(DeviceCommandReceipt.objects.count(), 0)

    def test_receipt_failure_rolls_back_issue_and_secret_digest(self):
        with patch('observations.device_commands.DeviceCommandReceipt.objects.create', side_effect=RuntimeError('synthetic write failure')):
            with self.assertRaises(RuntimeError): execute(self.event.pk, self.owner, 'issue', self.issue(), self.source.pk)
        self.assertEqual(DeviceCredential.objects.count(), 0)

    def test_receipt_failure_rolls_back_rotation(self):
        target = self.post(self.issue())['credential']['id']
        with patch('observations.device_commands.DeviceCommandReceipt.objects.create', side_effect=RuntimeError('synthetic write failure')):
            with self.assertRaises(RuntimeError): execute(self.event.pk, self.owner, 'rotate', self.issue(), self.source.pk, target)
        self.assertEqual(DeviceCredential.objects.count(), 1); self.assertIsNone(DeviceCredential.objects.get().revoked_at)

    def test_receipt_failure_rolls_back_create(self):
        with patch('observations.device_commands.DeviceCommandReceipt.objects.create', side_effect=RuntimeError('synthetic write failure')):
            with self.assertRaises(RuntimeError): execute(self.event.pk, self.owner, 'create', self.creation())
        self.assertEqual(Source.objects.count(), 1)

    def test_receipt_failure_rolls_back_revoke(self):
        target = self.post(self.issue())['credential']['id']
        with patch('observations.device_commands.DeviceCommandReceipt.objects.create', side_effect=RuntimeError('synthetic write failure')):
            with self.assertRaises(RuntimeError): execute(self.event.pk, self.owner, 'revoke', {'request_id': str(uuid.uuid4()), 'reason': 'rollback'}, self.source.pk, target)
        self.assertIsNone(DeviceCredential.objects.get().revoked_at)

    def test_recovery_csrf_is_required(self):
        c = Client(enforce_csrf_checks=True); c.force_login(self.owner)
        r = c.post(self.lookup, json.dumps(self.query(self.issue())), content_type='application/json', HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))
        self.assertEqual(r.status_code, 403)

    def test_device_bearer_not_authorized_for_recovery(self):
        token = self.post(self.issue())['token']; c = APIClient()
        r = c.post(self.lookup, self.query(self.issue()), format='json', HTTP_AUTHORIZATION='Device '+token)
        self.assertEqual(r.status_code, 403)

    def test_missing_or_stale_actor_header_denied(self):
        for actor in [None, str(self.other.pk)]:
            self.client.credentials(**({'HTTP_X_WORKFLOW_ACTOR': actor} if actor else {}))
            self.assertEqual(self.client.post(self.lookup, self.query(self.issue()), format='json').status_code, 403)

    def test_foreign_source_or_event_not_exposed(self):
        event = Event.objects.create(owner=self.other, name='isolated')
        source = Source.objects.create(event=event, device_label='foreign', kind='development', modality='audio')
        self.assertEqual(self.client.post(self.lookup, self.query(self.issue(), source_id=str(source.pk)), format='json').status_code, 404)
        self.assertEqual(self.client.post(self.lookup.replace(str(self.event.pk), str(event.pk)), self.query(self.issue(), source_id=str(source.pk)), format='json').status_code, 404)

    def test_active_credential_and_unavailable_target_deny_retry(self):
        target = self.post(self.issue())['credential']['id']
        self.assertEqual(self.check(self.query(self.issue()))['reason'], 'active_credential')
        DeviceCredential.objects.update(revoked_at=timezone.now())
        result = self.check(self.query(self.issue(), 'rotate', target_id=target))
        self.assertEqual(result['reason'], 'target_unavailable'); self.assertFalse(result['retry_allowed'])

    def test_recovery_get_disallowed(self):
        self.assertEqual(self.client.get(self.lookup).status_code, 405)

    def test_legacy_revoke_without_uuid_keeps_old_response(self):
        target = self.post(self.issue())['credential']['id']; url = self.base + target + '/revoke/'
        first = self.client.post(url, {'reason': 'legacy'}, format='json')
        again = self.client.post(url, {'reason': 'repeat'}, format='json')
        self.assertEqual(first.json(), again.json()); self.assertEqual(DeviceCommandReceipt.objects.count(), 1)

    def test_same_uuid_in_unrelated_owned_event_is_separate(self):
        command = self.creation(); execute(self.event.pk, self.owner, 'create', command)
        event = Event.objects.create(owner=self.owner, name='separate')
        result, status = execute(event.pk, self.owner, 'create', command)
        self.assertEqual(status, 201); self.assertEqual(result['confirmation']['event_id'], str(event.pk))
        self.assertEqual(DeviceCommandReceipt.objects.count(), 2)

    def test_committed_receipt_identity_survives_metadata_changes(self):
        command = self.issue(); first = self.post(command)
        self.source.device_label='renamed'; self.source.enabled=False; self.source.save()
        DeviceCredential.objects.update(label='renamed credential')
        proof = self.check(self.query(command))['confirmation']
        self.assertEqual(proof, first['confirmation'])


class DeviceCommandConcurrencyTests(Setup, TransactionTestCase):
    def worker(self, fn):
        close_old_connections()
        try:
            return fn()
        finally:
            connection.close()

    def test_same_issue_commits_once_and_token_once(self):
        command = self.issue()
        def run(): return execute(self.event.pk, self.owner, 'issue', command, self.source.pk)
        with ThreadPoolExecutor(max_workers=2) as pool:
            rows=list(pool.map(lambda _:self.worker(run), range(2)))
        self.assertEqual(sorted(r[1] for r in rows), [200,201])
        self.assertEqual(sum(bool(r[0].get('token')) for r in rows), 1)
        self.assertEqual(DeviceCredential.objects.count(), 1); self.assertEqual(DeviceCommandReceipt.objects.count(), 1)

    def test_same_request_cross_kind_only_one_commits(self):
        command = self.issue(); creation = self.creation(request_id=command['request_id'])
        def run(kind):
            try:
                execute(self.event.pk,self.owner,kind,creation if kind=='create' else command,None if kind=='create' else self.source.pk)
                return 'committed'
            except APIException as e:return e.status_code
        with ThreadPoolExecutor(max_workers=2) as pool:
            rows=list(pool.map(lambda k:self.worker(lambda:run(k)), ['create','issue']))
        self.assertIn('committed',rows); self.assertIn(409,rows); self.assertEqual(DeviceCommandReceipt.objects.count(),1)

    def test_close_and_issue_order_serializes_without_late_issue(self):
        command = self.issue()
        def close():
            with transaction.atomic():
                Event.objects.select_for_update().get(pk=self.event.pk)
                EventState.objects.create(event=self.event,ended_at=timezone.now())
            return 'closed'
        def send():
            try:return execute(self.event.pk,self.owner,'issue',command,self.source.pk)[1]
            except APIException as e:return e.status_code
        with ThreadPoolExecutor(max_workers=2) as pool:
            a=pool.submit(self.worker,close); b=pool.submit(self.worker,send); results=[a.result(),b.result()]
        self.assertIn(results[1],[201,409])
        q=recover(self.event.pk,self.owner,self.query(command))
        if results[1]==201:self.assertEqual(q['state'],'committed')
        else:self.assertEqual(q['reason'],'event_closed');self.assertEqual(DeviceCredential.objects.count(),0)
