import hashlib, uuid
from datetime import timedelta
from unittest.mock import patch
from django.contrib.auth import get_user_model
from django.test import TestCase, override_settings
from django.utils import timezone
from rest_framework.test import APIClient
from .models import Event, Source, DeviceCredential, MediaChunk
from .device_auth import issue_credential
from .media_wire import make_packet,parse_packet
from gatherings.models import EventState

class MediaTests(TestCase):
    def setUp(self):
        self.owner=get_user_model().objects.create_user(username='media-owner')
        self.event=Event.objects.create(owner=self.owner,name='Synthetic media')
        self.source=Source.objects.create(event=self.event,kind='meta_glasses',modality='video',device_label='synthetic')
        self.cred,self.token,_=issue_credential(self.source.id,self.owner,{'request_id':str(uuid.uuid4()),'label':'media','ttl_minutes':60})
        self.client=APIClient();self.client.credentials(HTTP_AUTHORIZATION='Device '+self.token)
        self.url=f'/api/device/events/{self.event.id}/sources/{self.source.id}/media/'
        self.stream=uuid.uuid4();self.frames=[(123,720,1280,False,b'\x00\x00\x00\x01\x26\x01\x80')]
        self.raw=make_packet(self.stream,0,self.frames)
    def send(self,raw=None,code=201,**headers):
        raw=self.raw if raw is None else raw
        h={'HTTP_X_CONTENT_SHA256':hashlib.sha256(raw).hexdigest(),**headers}
        r=self.client.post(self.url,raw,content_type='application/vnd.student-safety.hevc',**h)
        self.assertEqual(r.status_code,code,r.content);return r
    @override_settings(SAFETY_MEDIA_ROOT=None)
    def test_exact_native_bytes_and_receipt(self):
        r=self.send().json();self.assertEqual(bytes(MediaChunk.objects.get().packet),self.raw)
        self.assertEqual(r['sha256'],hashlib.sha256(self.raw).hexdigest());self.assertEqual(r['frames'],1)
    def test_response_loss_retry_same_identity(self):
        a=self.send().json();b=self.send(code=200).json();self.assertEqual(a['id'],b['id']);self.assertEqual(MediaChunk.objects.count(),1)
    def test_external_native_bytes_and_receipt(self):
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from fieldops.blobs import media_raw
        with TemporaryDirectory() as folder, override_settings(SAFETY_MEDIA_ROOT=folder):
            receipt=self.send().json()
            chunk=MediaChunk.objects.get()
            digest=hashlib.sha256(self.raw).hexdigest()
            self.assertEqual(bytes(chunk.packet),b'')
            self.assertEqual((chunk.digest,chunk.size,receipt['sha256'],receipt['id']),
                             (digest,len(self.raw),digest,str(chunk.pk)))
            self.assertEqual(Path(folder,digest[:2],digest).read_bytes(),self.raw)
            self.assertEqual(media_raw(chunk),self.raw)
            replay=self.send(code=200).json()
            self.assertEqual((replay['id'],replay['sha256']),(receipt['id'],digest))
            self.assertEqual(MediaChunk.objects.count(),1)

    def test_conflicting_bytes(self):
        self.send();self.send(make_packet(self.stream,0,[(124,*self.frames[0][1:])]),409)
    def test_gap_and_reverse(self):
        self.send(make_packet(self.stream,1,self.frames),409);self.send()
        self.send(make_packet(self.stream,2,self.frames),409);self.send(make_packet(self.stream,1,self.frames))
    def test_terminal_is_final_and_idempotent(self):
        self.send();end=make_packet(self.stream,1,terminal=True);self.send(end);self.send(end,200)
        self.send(make_packet(self.stream,2,self.frames),409)
    def test_empty_stream_terminal_rejected(self): self.send(make_packet(self.stream,0,terminal=True),409)
    def test_closure_preserves_retry_and_rejects_new(self):
        self.send();EventState.objects.create(event=self.event,ended_at=timezone.now())
        self.send(code=200);self.send(make_packet(self.stream,1,self.frames),409)
        self.send(make_packet(self.stream,1,terminal=True));self.assertEqual(MediaChunk.objects.count(),2)
    def test_revocation_blocks_retry_without_deleting(self):
        self.send();DeviceCredential.objects.filter(pk=self.cred.pk).update(revoked_at=timezone.now())
        self.send(code=401);self.assertEqual(MediaChunk.objects.count(),1)
    def test_expired(self):
        DeviceCredential.objects.filter(pk=self.cred.pk).update(expires_at=timezone.now()-timedelta(seconds=1));self.send(code=401)
    def test_disabled_source(self): Source.objects.filter(pk=self.source.pk).update(enabled=False);self.send(code=401)
    def test_inactive_owner(self): get_user_model().objects.filter(pk=self.owner.pk).update(is_active=False);self.send(code=401)
    def test_wrong_scope(self):
        s=Source.objects.create(event=self.event,kind='meta_glasses',modality='video',device_label='other')
        self.url=self.url.replace(str(self.source.id),str(s.id));self.send(code=403)
    def test_wrong_event(self): self.url=self.url.replace(str(self.event.id),str(uuid.uuid4()));self.send(code=404)
    def test_bad_digest(self): self.send(code=400,HTTP_X_CONTENT_SHA256='0'*64)
    def test_no_auth(self): self.client.credentials();self.send(code=401)
    def test_bounded_input(self): self.send(b'x'*524289,400)
    def test_truncated_and_trailing(self):
        for raw in (b'',self.raw[:-1],self.raw+b'X'):
            self.send(raw,400)
    def test_compression_rejected(self): self.send(code=400,HTTP_CONTENT_ENCODING='gzip')
    def test_modality_rejected(self): Source.objects.filter(pk=self.source.pk).update(modality='location');self.send(code=403)
    def test_teacher_exact_receipt_closed_and_revoked(self):
        self.send();EventState.objects.create(event=self.event,ended_at=timezone.now())
        DeviceCredential.objects.filter(pk=self.cred.pk).update(revoked_at=timezone.now())
        self.client.credentials();self.client.force_login(self.owner)
        url=self.url.replace('/api/device/','/api/input/').replace('/media/','/media-receipt/')
        data={'stream_id':str(self.stream),'sequence':0,'sha256':hashlib.sha256(self.raw).hexdigest()}
        self.assertEqual(self.client.post(url,data,format='json').status_code,403)
        r=self.client.post(url,data,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk))
        self.assertEqual(r.json()['state'],'received')
        data['sha256']='0'*64
        self.assertEqual(self.client.post(url,data,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.owner.pk)).status_code,409)
        other=get_user_model().objects.create_user(username='other');self.client.force_login(other)
        self.assertEqual(self.client.post(url,data,format='json',HTTP_X_WORKFLOW_ACTOR=str(other.pk)).status_code,404)
    def test_wire_roundtrip_and_invalid_dimensions(self):
        self.assertEqual(parse_packet(self.raw),(self.stream,0,False,self.frames))
        with self.assertRaises(ValueError): make_packet(self.stream,0,[(1,2203,2938,False,b'x')])
    def test_quota_preserves_existing(self):
        self.send()
        with self.settings(TOTAL_STORAGE_LIMIT_BYTES=len(self.raw)):
            self.send(make_packet(self.stream,1,self.frames),507)
        self.assertEqual(MediaChunk.objects.count(),1)
    def test_capacity_reports_current_source_without_raw_media(self):
        self.send();r=self.client.get(self.url)
        self.assertEqual(r.status_code,200);v=r.json()
        self.assertEqual(v['retained_bytes'],len(self.raw));self.assertEqual(v['retained_packets'],1)
        self.assertEqual(v['source_id'],str(self.source.pk));self.assertFalse(v['automatic_deletion'])
        self.assertTrue(v['new_capture_allowed']);self.assertNotIn('packet',v);self.assertNotIn('global_used',v)
    def test_capacity_closed_preserves_counts(self):
        self.send();EventState.objects.create(event=self.event,ended_at=timezone.now())
        v=self.client.get(self.url).json();self.assertTrue(v['event_closed']);self.assertFalse(v['new_capture_allowed']);self.assertEqual(v['retained_packets'],1)
    def test_capacity_requires_credential_and_exact_scope(self):
        self.assertEqual(self.client.get(self.url.replace(str(self.source.id),str(uuid.uuid4()))).status_code,403)
        self.assertEqual(self.client.get(self.url.replace(str(self.event.id),str(uuid.uuid4()))).status_code,404)
        self.client.credentials();self.assertEqual(self.client.get(self.url).status_code,401)
    def test_capacity_revocation(self):
        DeviceCredential.objects.filter(pk=self.cred.pk).update(revoked_at=timezone.now())
        self.assertEqual(self.client.get(self.url).status_code,401)
    def test_terminal_reserved_when_quota_reached(self):
        self.send();end=make_packet(self.stream,1,terminal=True)
        with self.settings(TOTAL_STORAGE_LIMIT_BYTES=len(self.raw)):
            self.send(make_packet(self.stream,1,self.frames),507)
            self.send(end);self.send(end,200)
        self.assertEqual(MediaChunk.objects.count(),2)
        self.send(make_packet(self.stream,2,terminal=True),409)
        self.send(make_packet(uuid.uuid4(),0,terminal=True),409)
