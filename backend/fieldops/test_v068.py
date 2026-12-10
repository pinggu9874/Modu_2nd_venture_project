import json,hashlib,tempfile
from django.test import TestCase,override_settings
from django.utils import timezone
from rest_framework.test import APIClient
from . import tests as fx
from .models import FieldPacket,StorageUsage
from .blobs import field_payload
from gatherings.models import EventState

class TransportTests(TestCase):
    setUp=fx.FieldTests.setUp
    cmd=fx.FieldTests.cmd
    packet=fx.FieldTests.packet
    post=fx.FieldTests.post
    def aud(self):
        return self.packet(kind='audio',payload={'codec':'pcm_s16le','sample_rate':16000,'channels':1,'pcm':'A'*4096,'presentation_time_us':0,'origin':'glasses_dat'})
    def batch(self,items,sha=None):
        raw=json.dumps({'packets':items}).encode()
        return APIClient().generic('POST',f'/api/device/events/{self.event.pk}/sources/{self.audio.pk}/field-packets-batch/',raw,content_type='application/json',HTTP_AUTHORIZATION='Device '+self.atoken,HTTP_X_CONTENT_SHA256=sha or hashlib.sha256(raw).hexdigest())
    def test_large_and_mixed_replay(self):
        items=[self.aud() for _ in range(16)]
        first=self.batch(items);self.assertEqual(first.status_code,200);self.assertEqual(len(first.data['receipts']),16)
        self.assertTrue(all(r['status']=='received' for r in first.data['receipts']))
        wrong=dict(items[1],monotonic_ms=999)
        mixed=self.batch([items[0],wrong,dict(self.aud(),session_id=fx.uid()),self.aud(),items[0]])
        self.assertEqual([r['status'] for r in mixed.data['receipts']],['received','rejected','rejected','received','received'])
        self.assertEqual(mixed.data['receipts'][0]['packet_id'],first.data['receipts'][0]['packet_id'])
        self.assertEqual(self.batch(items,'0'*64).status_code,400)
        self.assertEqual(FieldPacket.objects.count(),17)
        self.assertEqual(StorageUsage.objects.get(pk='global').field_packets,17)
    def test_blob_and_cleanup(self):
        p=self.aud()
        with tempfile.TemporaryDirectory() as folder,override_settings(SAFETY_MEDIA_ROOT=folder):
            receipt=self.batch([p]).data['receipts'][0];row=FieldPacket.objects.get()
            self.assertNotIn('pcm',row.payload);self.assertEqual(field_payload(row.payload),p['payload'])
            exact={k:receipt[k] for k in ('packet_id','request_id','session_id','digest')}
            approval=fx.uid();args={**exact,'reason':'Synthetic device copy cleanup','operation_id':approval}
            path=f'/api/field/events/{self.event.pk}/sources/{self.audio.pk}/approve-cleanup/'
            def approve():return self.client.post(path,args,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.user.pk))
            self.assertEqual(approve().status_code,409)
            EventState.objects.create(event=self.event,ended_at=timezone.now())
            self.assertEqual(approve().status_code,200)
            verify=f'/api/device/events/{self.event.pk}/sources/{self.audio.pk}/verify-cleanup/'
            def check(body):return APIClient().post(verify,{**exact,'body':body,'approval':approval},format='json',HTTP_AUTHORIZATION='Device '+self.atoken)
            self.assertEqual(check(p).status_code,200)
            self.assertEqual(check(dict(p,monotonic_ms=2)).status_code,409)
            self.assertEqual(FieldPacket.objects.count(),1)
    def test_event_cap_no_partial_charges(self):
        with override_settings(EVENT_STORAGE_LIMIT_BYTES=5000):
            r=self.batch([self.aud(),self.aud()])
            self.assertEqual([v['status'] for v in r.data['receipts']],['received','rejected'])
            self.assertEqual(StorageUsage.objects.get(pk='global').field_packets,1)

    def test_full_event_leaves_second_event_open(self):
        from observations.models import Event,Source
        from observations.device_auth import issue_credential
        from . import services as svc
        with override_settings(EVENT_STORAGE_LIMIT_BYTES=5000):
            for _ in range(2):self.batch([self.aud()])
            self.assertEqual(FieldPacket.objects.count(),1)
            event=Event.objects.create(owner=self.user,name='second')
            src=Source.objects.create(event=event,kind='meta_glasses',modality='audio',device_label='second')
            sid=fx.uid()
            svc.command(event.pk,self.user,dict(request_id=fx.uid(),expected_revision=0,action='start_session',data=dict(session_id=sid,label='second',sources=[str(src.pk)])))
            _,token,_=issue_credential(src.pk,self.user,{'request_id':fx.uid(),'label':'second'})
            raw=json.dumps({'packets':[dict(self.aud(),session_id=sid)]}).encode()
            r=APIClient().generic('POST',f'/api/device/events/{event.pk}/sources/{src.pk}/field-packets-batch/',raw,content_type='application/json',HTTP_AUTHORIZATION='Device '+token)
            self.assertEqual(r.data['receipts'][0]['status'],'received')
            self.assertEqual(StorageUsage.objects.get(pk='global').field_packets,2)
