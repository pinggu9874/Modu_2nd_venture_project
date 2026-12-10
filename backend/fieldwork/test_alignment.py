import uuid
from datetime import timedelta
from django.utils import timezone
from django.contrib.auth import get_user_model
from django.test import TestCase
from rest_framework.exceptions import PermissionDenied
from observations.models import Event, Source, MediaChunk
from observations.device_auth import issue_credential, DevicePrincipal
from observations.media_wire import make_packet
from fieldops import services as field
from fieldops.models import FieldPacket, CaptureSession, ChannelBinding
from . import services
from .alignment import video_time

class AlignmentTests(TestCase):
    def setUp(self):
        self.user=get_user_model().objects.create_user('alignment-teacher')
        self.event=Event.objects.create(owner=self.user,name='Synthetic alignment')
        self.loc=Source.objects.create(event=self.event,device_label='phone',kind='smartphone',modality='location')
        self.video=Source.objects.create(event=self.event,device_label='glasses',kind='meta_glasses',modality='video')
        self.session=CaptureSession.objects.create(event=self.event,teacher=self.user,label='Clock fixture')
        self.binding=ChannelBinding.objects.create(session=self.session,source=self.loc)
        ChannelBinding.objects.create(session=self.session,source=self.video)
        self.cred,_,_=issue_credential(self.loc.pk,self.user,{'request_id':str(uuid.uuid4()),'label':'synthetic'})
        self.vcred,_,_=issue_credential(self.video.pk,self.user,{'request_id':str(uuid.uuid4()),'label':'synthetic video'})
        self.stream=uuid.uuid4()

    def packet(self):
        return dict(request_id=str(uuid.uuid4()),session_id=str(self.session.pk),boot_id=str(uuid.uuid4()),sequence=1,
            monotonic_ms=1000,observed_at=timezone.now().isoformat(),kind='clock_anchor',
            payload=dict(video_source_id=str(self.video.pk),stream_id=str(self.stream),
                first_pts_us=1000000,phone_elapsed_ms=1000,anchor_error_ms=1,basis='phone_callback_receipt'))

    def media(self,pts):
        raw=make_packet(self.stream,0,[(pts,720,1280,False,b'synthetic-hevc')])
        return MediaChunk.objects.create(source=self.video,device_credential=self.vcred,stream_id=self.stream,
            sequence=0,digest='f'*64,size=len(raw),frames=1,packet=raw)

    def test_anchor_is_same_session_and_immutable(self):
        data=self.packet()
        principal=DevicePrincipal(self.cred.pk,self.loc.pk)
        first=field.ingest(principal,self.event.pk,self.loc.pk,data)
        self.assertEqual(first,field.ingest(principal,self.event.pk,self.loc.pk,data))
        row=FieldPacket.objects.get(pk=first['packet_id'])
        media=self.media(2000000)
        result=video_time(self.event,media)
        self.assertEqual(field.instant(result['estimated_phone_time']),row.observed_at+timedelta(seconds=1))
        self.assertTrue(result['time_uncertain'])
        self.assertIsNone(result['capture_latency_ms'])
        self.assertIsNone(result['observed_at'])
        refs=services.evidence(self.event,[{'type':'video','id':str(media.pk)}])
        self.assertEqual(refs[0]['anchor_id'],str(row.pk))

    def test_unrelated_source_rejected(self):
        foreign=Source.objects.create(event=self.event,device_label='other',kind='meta_glasses',modality='video')
        data=self.packet()
        data['payload']['video_source_id']=str(foreign.pk)
        with self.assertRaises(PermissionDenied):
            field.ingest(DevicePrincipal(self.cred.pk,self.loc.pk),self.event.pk,self.loc.pk,data)
        self.assertFalse(FieldPacket.objects.exists())

    def test_unanchored_video_has_unknown_capture_time(self):
        result=video_time(self.event,self.media(1000000))
        self.assertEqual(result['time_basis'],'server_receipt_only')
        self.assertIsNone(result['observed_at'])

    def test_clock_discontinuity_not_fabricated(self):
        field.ingest(DevicePrincipal(self.cred.pk,self.loc.pk),self.event.pk,self.loc.pk,self.packet())
        self.assertNotIn('estimated_phone_time',video_time(self.event,self.media(1000000000000)))

    def test_status_extended_fields_validate(self):
        data=self.packet()
        data['kind']='status'
        data['payload']=dict(battery_percent=75,permission='granted',connection='connected',
            storage_bytes=1000,free_bytes=1000000000,network='wifi',capture='allowed',
            location_permission='granted',microphone_permission='denied',notification_permission='granted')
        self.assertEqual(field.validate_packet(data,'location'),data)
