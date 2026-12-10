"""Opt-in API benchmark with distinct IDs, same bytes, alternating order."""
import base64,json,statistics,time
from django.test import TestCase
from rest_framework.test import APIClient
from . import tests as fixtures

class EndpointBench(TestCase):
    setUp=fixtures.FieldTests.setUp
    cmd=fixtures.FieldTests.cmd
    packet=fixtures.FieldTests.packet
    def test_sixteen(self):
        client=APIClient();client.credentials(HTTP_AUTHORIZATION='Device '+self.atoken)
        url=f'/api/device/events/{self.event.pk}/sources/{self.audio.pk}/'
        payload=dict(codec='pcm_s16le',sample_rate=16000,channels=1,pcm=base64.b64encode(bytes(2048)).decode(),
            presentation_time_us=42,origin='glasses_dat')
        times={1:[],16:[]}
        for width in [1,16,16,1,1,16]:
            pieces=[json.dumps(self.packet(kind='audio',payload=payload),separators=(',',':')) for _ in range(160)]
            begin=time.perf_counter()
            for n in range(0,len(pieces),width):
                if width==1:response=client.generic('POST',url+'field-packets/',pieces[n].encode(),content_type='application/json')
                else:response=client.generic('POST',url+'field-packets-batch/',json.dumps({'packets':pieces[n:n+16]}).encode(),content_type='application/json')
                self.assertEqual(response.status_code,200)
                if width==16:self.assertEqual([r['status'] for r in response.data['receipts']],['received']*16)
            times[width].append(round(time.perf_counter()-begin,4))
        print('BATCH68 '+json.dumps(dict(pieces=160,pcm_bytes=2048,single_requests=160,batch_requests=10,
            single_seconds=times[1],batch_seconds=times[16],single_median=statistics.median(times[1]),batch_median=statistics.median(times[16]))))
