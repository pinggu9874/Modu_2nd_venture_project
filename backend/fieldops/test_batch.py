import hashlib
import json
from django.test import TestCase, override_settings
from rest_framework.test import APIClient
from . import tests as fixtures
from .models import FieldPacket
from .views import BATCH_MEDIA, MAX_BATCH_BYTES


class BatchTests(TestCase):
    setUp = fixtures.FieldTests.setUp
    cmd = fixtures.FieldTests.cmd
    packet = fixtures.FieldTests.packet
    post = fixtures.FieldTests.post

    def wire(self, **fields):
        payload = {'codec':'pcm_s16le', 'sample_rate':16000, 'channels':1, 'pcm':'//8=',
                   'presentation_time_us':125, 'origin':'glasses_dat'}
        return json.dumps(self.packet(kind='audio', payload=payload, **fields)).replace('//8',r'\/\/8')

    def send(self, wires, token=None, source=None, version=1):
        body = json.dumps({'packets':wires, 'version':version})
        return self.raw(body, token, source)

    def raw(self, body, token=None, source=None):
        return APIClient().generic('POST', f'/api/device/events/{self.event.pk}/sources/{source or self.audio.pk}/field-packets/',
            body, content_type=BATCH_MEDIA, HTTP_AUTHORIZATION='Device '+(token or self.atoken))

    def test_replay_then_mixed_preserves_individual_receipts_and_exact_bytes(self):
        wires = [self.wire() for _ in range(16)]
        first = self.send(wires)
        self.assertEqual(first.status_code, 200)
        receipts = first.data['receipts']
        second = self.send(wires[::-1])
        self.assertEqual(second.data['receipts'], receipts[::-1])
        self.assertEqual(len({r['packet_id'] for r in receipts}),16)
        for w, r in zip(wires, receipts):
            self.assertEqual(r['wire_sha256'],hashlib.sha256(w.encode()).hexdigest())
            self.assertEqual(r['request_id'],json.loads(w)['request_id'])
        mixed = self.send(wires[:2] + [self.wire()])
        self.assertEqual(mixed.data['receipts'][:2], receipts[:2])
        self.assertEqual(FieldPacket.objects.count(),17)
        self.cmd('end_session',{'session_id':self.session})
        self.assertEqual(self.send(wires).data,first.data)
        self.assertEqual(self.send([wires[0], self.wire()]).status_code,409)
        self.assertEqual(FieldPacket.objects.count(),17)

    def test_legacy_single_then_batch(self):
        w = self.wire()
        single = self.post(json.loads(w),self.atoken,self.audio.pk)
        batch = self.send([w]).data['receipts'][0]
        for k in ('digest','packet_id','received_at','request_id','session_id','source_id'):
            self.assertEqual(batch[k],single.data[k])

    def test_same_wire_receipt_in_both_batch_contracts_in_either_order(self):
        def newer(wire):
            raw = json.dumps({'packets': [wire]}).encode()
            return APIClient().generic(
                'POST', f'/api/device/events/{self.event.pk}/sources/{self.audio.pk}/field-packets-batch/',
                raw, content_type='application/json', HTTP_AUTHORIZATION='Device ' + self.atoken,
                HTTP_X_CONTENT_SHA256=hashlib.sha256(raw).hexdigest())

        legacy = lambda wire: self.send([wire])
        for first, replay in ((legacy, newer), (newer, legacy)):
            wire = self.wire()
            left, right = first(wire), replay(wire)
            self.assertEqual((left.status_code, right.status_code), (200, 200))
            a, b = left.data['receipts'][0], right.data['receipts'][0]
            for key in ('digest','packet_id','received_at','request_id','session_id','source_id','wire_sha256'):
                self.assertEqual(a[key], b[key], key)
            self.assertEqual(a['wire_sha256'], hashlib.sha256(wire.encode()).hexdigest())
        self.assertEqual(FieldPacket.objects.count(), 2)

    def test_conflicts_rollback_including_last_piece(self):
        w = self.wire()
        self.assertEqual(self.send([w]).status_code,200)
        for bad in (w.replace('"monotonic_ms": 1','"monotonic_ms": 2'),
                    w.replace(json.loads(w)['request_id'],fixtures.uid())):
            self.assertEqual(self.send([self.wire(),bad]).status_code,409)
        self.assertEqual(self.send([w,w]).status_code,409)
        self.assertEqual(FieldPacket.objects.count(),1)

    def test_auth_origin_and_session_scope(self):
        w = self.wire()
        self.assertEqual(self.send([w], self.token).status_code,403)
        self.assertEqual(self.send([w], self.token, self.loc.pk).status_code,403)
        self.assertEqual(self.send([w, self.wire(session_id=fixtures.uid())]).status_code,403)
        self.assertEqual(self.send([w.replace('glasses_dat','phone_microphone')]).status_code,403)
        self.assertEqual(self.send([w],'invalid').status_code,401)
        self.assertEqual(FieldPacket.objects.count(),0)

    def test_malformed_truncated_oversize_never_partially_written(self):
        w = self.wire()
        cases = [[],[w]*17,[w,2],[w,'{}'],[w,w[:-1]],[w,w.replace('"kind":','"kind":"audio","kind":')],
                 [w,w+' '*32768]]
        for wires in cases:
            with self.subTest(length=len(wires)):
                self.assertEqual(self.send(wires).status_code,400)
        self.assertEqual(self.raw(' '*MAX_BATCH_BYTES+'{}').status_code,400)
        for version in (True,2):
            self.assertEqual(self.send([w],version=version).status_code,400)
        self.assertEqual(FieldPacket.objects.count(),0)

    def test_total_quota_is_atomic_and_replay_free(self):
        w=self.wire()
        self.assertEqual(self.send([w]).status_code,200)
        size=FieldPacket.objects.get().size
        with override_settings(FIELD_STORAGE_LIMIT_BYTES=size*3-1):
            self.assertEqual(self.send([w,self.wire(),self.wire()]).status_code,409)
            self.assertEqual(self.send([w]).status_code,200)
        self.assertEqual(FieldPacket.objects.count(),1)
