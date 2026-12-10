import base64,hashlib,json
from datetime import timedelta,datetime,timezone as tz
from django.test import TestCase
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Source,DeviceCredential
from fieldops.models import ChannelBinding,OfflineRecord,FieldPacket
from gatherings.models import EventState
from . import tests as fx
from .offline import grant

class OfflineTests(TestCase):
    setUp=fx.FieldTests.setUp
    cmd=fx.FieldTests.cmd
    packet=fx.FieldTests.packet
    def policy(self,**v):
        url=f'/api/field/events/{self.event.pk}/offline-settings/'
        self.client.force_login(self.user)
        return self.client.post(url,dict({'location':0,'status':0,'audio':0,'video':0},**v),format='multipart')
    def issue(self):
        return grant(ChannelBinding.objects.select_related('session__event').get(pk=self.loc.pk),self.cred)
    def make(self,g,ch='location',offset=0):
        if ch=='location':p=self.packet(observed_at=datetime.fromtimestamp((g['issued']+offset)/1000,tz.utc).isoformat())
        else:p=self.packet(kind='status',observed_at=datetime.fromtimestamp((g['issued']+offset)/1000,tz.utc).isoformat(),payload={'battery_percent':90,'permission':'granted','connection':'unknown'})
        return {'id':p['request_id'],'channel':ch,'offset_ms':offset,'uncertainty_ms':0,'payload':p}
    def deposit(self,g,d,token=None):
        raw=json.dumps(d).encode()
        url=f'/api/device/events/{self.event.pk}/sources/{self.loc.pk}/offline-deposit/'
        return APIClient().generic('POST',url,raw,content_type='application/json',HTTP_AUTHORIZATION='Device '+(token or self.token),
            HTTP_X_CONTENT_SHA256=hashlib.sha256(raw).hexdigest(),HTTP_X_OFFLINE_TICKET=g['ticket'])
    def test_default_explicit_scope_expiry_and_replay(self):
        self.assertIsNone(self.issue());self.assertEqual(self.policy(location=11).status_code,400)
        self.assertEqual(self.policy(location=10,status=2).status_code,200);g=self.issue()
        self.assertEqual(set(g['channels']),{'location','status'})
        d=self.make(g);r=self.deposit(g,d);self.assertEqual(r.status_code,201,r.content)
        self.assertEqual(r.data['disposition'],'verified_offline')
        self.assertEqual(self.deposit(g,d).data,r.data)
        timeout=self.deposit(g,self.make(g,'status',120000));self.assertEqual(timeout.data['disposition'],'quarantined')
        bad=dict(self.make(g),channel='audio');self.assertEqual(self.deposit(g,bad).status_code,403)
        self.assertEqual(self.deposit(g,d,'invalid').status_code,403)
        self.assertEqual(OfflineRecord.objects.count(),2)
        from .services import locations
        self.assertEqual(locations(self.event)[0]['packet_id'],d['id'])
    def test_close_and_revocation_do_not_accept_normal_records(self):
        self.policy(location=10);g=self.issue()
        t=datetime.fromtimestamp(g['issued']/1000,tz.utc)
        EventState.objects.create(event=self.event,ended_at=t)
        self.cred.revoked_at=t;self.cred.save()
        d=self.make(g);r=self.deposit(g,d)
        self.assertEqual(r.status_code,201);self.assertEqual(r.data['disposition'],'quarantined')
        self.assertEqual(self.deposit(g,d).data,r.data);self.assertEqual(FieldPacket.objects.count(),0)
        from .services import locations
        self.assertIsNone(locations(self.event)[0]['position'])
    def test_video_audio_independent(self):
        video=Source.objects.create(event=self.event,modality='video',kind='meta_glasses',device_label='test')
        ChannelBinding.objects.create(session_id=self.session,source=video)
        from observations.device_auth import issue_credential
        issue_credential(video.pk,self.user,{'request_id':fx.uid(),'label':'test'})
        self.policy(audio=1,video=2);g=self.issue();self.assertEqual(set(g['channels']),{'audio','video'})
        d={'id':fx.uid(),'channel':'video','offset_ms':0,'uncertainty_ms':0,'payload':{'stream':fx.uid(),'pts':10,'width':720,'height':1280,'config':False,'hevc':'AAE='}}
        self.assertEqual(self.deposit(g,d).data['disposition'],'verified_offline')

    def test_source_reenabled_does_not_erase_revocation(self):
        self.policy(location=10);g=self.issue()
        Source.objects.filter(pk=self.loc.pk).update(enabled=False)
        Source.objects.filter(pk=self.loc.pk).update(enabled=True)
        r=self.deposit(g,self.make(g,offset=300))
        self.assertEqual(r.data['disposition'],'quarantined')
        self.assertIn(r.data['reason'],('permission_revoked_since_grant','permission_changed_before_upload'))
