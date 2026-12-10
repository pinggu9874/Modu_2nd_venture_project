"""Optional matched workload; explicit test label, never writes the field database."""
import base64, json, statistics, time
from django.test import TestCase
from . import tests as fixtures
from .test_batch import BatchTests

class LoopbackBenchmark(TestCase):
    setUp = fixtures.FieldTests.setUp
    cmd = fixtures.FieldTests.cmd
    packet = fixtures.FieldTests.packet
    post = fixtures.FieldTests.post
    raw = BatchTests.raw
    send = BatchTests.send

    def test_same_payload_volume(self):
        # Warm/cold order is balanced. Each trial uses new IDs; duplicates would not measure insertion.
        payload={'codec':'pcm_s16le','sample_rate':16000,'channels':1,'pcm':base64.b64encode(bytes(2048)).decode(),
                 'presentation_time_us':0,'origin':'glasses_dat'}
        results={1:[],8:[]}
        for width in [1,8,8,1,1,8]:
            packets=[self.packet(kind='audio',payload=payload) for _ in range(160)]
            wires=[json.dumps(p,separators=(',',':')) for p in packets]
            begin=time.perf_counter()
            for i in range(0,160,width):
                response=self.post(packets[i],self.atoken,self.audio.pk) if width==1 else self.send(wires[i:i+width])
                self.assertEqual(response.status_code,200,(width,i,getattr(response,'data',response.content[:180])))
            results[width].append(round(time.perf_counter()-begin,4))
        print('V067_BENCH '+json.dumps({'audio_pieces_per_trial':160,'pcm_bytes_per_piece':2048,
            'single_requests':160,'batch_requests':20,'single_elapsed_s':results[1],'batch_elapsed_s':results[8],
            'single_median_s':statistics.median(results[1]),'batch_median_s':statistics.median(results[8]),
            'scope':'Django APIClient + isolated PostgreSQL; no radio/TLS/Android filesystem'}))
