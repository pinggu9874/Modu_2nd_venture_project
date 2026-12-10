import uuid,base64,copy
from datetime import timedelta
from django.test import TestCase,override_settings
from django.contrib.auth import get_user_model
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Event,Source,Observation
from observations.device_auth import issue_credential,DevicePrincipal
from gatherings.models import EventState,Membership
from operations.models import ParticipantSourceLink,SafetyCase
from . import services as s
from .models import *

def uid():return str(uuid.uuid4())
class FieldTests(TestCase):
    def setUp(self):
        self.user=get_user_model().objects.create_user('teacher');self.student=get_user_model().objects.create_user('student');self.other=get_user_model().objects.create_user('outsider')
        self.event=Event.objects.create(owner=self.user,name='synthetic');self.member=Membership.objects.create(event=self.event,user=self.student,role='student',display_name='합성 학생')
        self.loc=Source.objects.create(event=self.event,device_label='GPS',kind='smartphone',modality='location');self.audio=Source.objects.create(event=self.event,device_label='DAT',kind='meta_glasses',modality='audio')
        self.session=uid();self.start=self.cmd('start_session',{'session_id':self.session,'label':'S21','sources':[str(self.loc.pk),str(self.audio.pk)]})
        self.cred,self.token,_=issue_credential(self.loc.pk,self.user,{'request_id':uid(),'label':'test'})
        self.acred,self.atoken,_=issue_credential(self.audio.pk,self.user,{'request_id':uid(),'label':'audio'})
        self.principal=DevicePrincipal(self.cred.pk,self.loc.pk)
        self.client=APIClient();self.client.force_authenticate(self.user)
    def cmd(self,action,data,revision=None,rid=None):
        st=FieldState.objects.filter(event=self.event).first()
        d={'request_id':rid or uid(),'action':action,'expected_revision':revision if revision is not None else st.revision if st else 0,'data':data}
        return s.command(self.event.pk,self.user,d)
    def packet(self,**extra):
        return {'request_id':uid(),'session_id':self.session,'boot_id':uid(),'sequence':0,'monotonic_ms':1,'observed_at':timezone.now().isoformat(),'kind':'location','payload':{'lat':37.5,'lon':127.1,'accuracy_m':5},**extra}
    def post(self,p,token=None,source=None):
        c=APIClient();return c.post(f'/api/device/events/{self.event.pk}/sources/{source or self.loc.pk}/field-packets/',p,format='json',HTTP_AUTHORIZATION='Device '+(token or self.token))
    def test_duplicate_exact_receipt_and_conflict(self):
        p=self.packet();a=self.post(p);b=self.post(p);self.assertEqual(a.status_code,200);self.assertEqual(a.data,b.data);self.assertEqual(FieldPacket.objects.count(),1)
        p['payload']['lat']=38;self.assertEqual(self.post(p).status_code,409)
    def test_sequence_boot_restart(self):
        p=self.packet();self.post(p);q=copy.deepcopy(p);q['request_id']=uid();self.assertEqual(self.post(q).status_code,409);q['boot_id']=uid();self.assertEqual(self.post(q).status_code,200)
    def test_closed_preserves_and_duplicate_reconciles(self):
        p=self.packet();self.post(p);self.cmd('end_session',{'session_id':self.session});self.assertEqual(self.post(p).status_code,200);self.assertEqual(self.post(self.packet()).status_code,409);self.assertEqual(FieldPacket.objects.count(),1)
    def test_event_closed_after_response_loss(self):
        p=self.packet();self.post(p);EventState.objects.create(event=self.event,ended_at=timezone.now());self.assertEqual(self.post(p).status_code,200);self.assertEqual(self.post(self.packet()).status_code,409)
    def test_auth_scope_revocation(self):
        p=self.packet();self.assertEqual(self.post(p,self.atoken).status_code,403);self.cred.revoked_at=timezone.now();self.cred.save();self.assertEqual(self.post(p).status_code,401)
    def test_user_revocation(self):
        self.user.is_active=False;self.user.save();self.assertEqual(self.post(self.packet()).status_code,401)
    def test_session_mismatch(self):
        self.assertEqual(self.post(self.packet(session_id=uid())).status_code,403)
    def test_malformed_packets(self):
        for field,value in [('sequence',True),('sequence',-1),('monotonic_ms',-2),('observed_at','2026-10-31T11:00:00'),('kind','video'),('payload',{'lat':200,'lon':0,'accuracy_m':1}),('payload',{'lat':0,'lon':0,'accuracy_m':-1}),('request_id','bad')]:
            with self.subTest(field=field,value=value):self.assertEqual(self.post(self.packet(**{field:value})).status_code,400)
    def test_audio_receipt_origin_and_content(self):
        payload={'codec':'pcm_s16le','sample_rate':16000,'channels':1,'pcm':base64.b64encode(b'\x00\x01'*200).decode(),'presentation_time_us':123,'origin':'glasses_dat'}
        p=self.packet(kind='audio',payload=payload);self.assertEqual(self.post(p,self.atoken,self.audio.pk).status_code,200)
        p['request_id']=uid();p['payload']['origin']='synthetic';self.assertEqual(self.post(p,self.atoken,self.audio.pk).status_code,403)
        p['payload']['origin']='glasses_dat';p['payload']['pcm']='AA==';self.assertEqual(self.post(p,self.atoken,self.audio.pk).status_code,400)
    def test_future_input_never_becomes_current(self):
        self.post(self.packet(observed_at=(timezone.now()+timedelta(hours=1)).isoformat()));self.assertTrue(FieldPacket.objects.get().clock_skew);self.assertIsNone(s.locations(self.event)[0]['position'])
    def test_reverse_order_uses_measurement_time(self):
        p=self.packet();self.post(p);old=self.packet(observed_at=(timezone.now()-timedelta(minutes=1)).isoformat());old['payload']['lat']=36;self.post(old);self.assertEqual(s.locations(self.event)[0]['position']['lat'],37.5)
    @override_settings(FIELD_STORAGE_LIMIT_BYTES=1)
    def test_quota_preserves_existing(self):
        self.assertEqual(self.post(self.packet()).status_code,409);self.assertEqual(FieldPacket.objects.count(),0)
    def test_command_idempotence_after_revision_change(self):
        request={'request_id':uid(),'action':'set_mode','expected_revision':1,'data':{'mode':'moving'}}
        result=s.command(self.event.pk,self.user,request);self.cmd('set_mode',{'mode':'rest'});self.assertEqual(s.command(self.event.pk,self.user,request),result)
        request['data']['mode']='free'
        with self.assertRaises(s.Conflict):s.command(self.event.pk,self.user,request)
    def test_revision_conflict_no_loss(self):
        with self.assertRaises(s.Conflict):self.cmd('set_mode',{'mode':'free'},0)
        self.assertEqual(FieldState.objects.get().mode,'preparation')
    def test_student_denied_teacher_state(self):
        self.client.force_authenticate(self.student);self.assertEqual(self.client.get(f'/api/field/events/{self.event.pk}/snapshot/').status_code,403)
    def test_cross_event_denied(self):
        self.client.force_authenticate(self.other);self.assertEqual(self.client.get(f'/api/field/events/{self.event.pk}/snapshot/').status_code,404)
    def test_recovery_requires_actor(self):
        d={'request_id':uid(),'action':'set_mode','expected_revision':1,'data':{'mode':'free'}};url=f'/api/field/events/{self.event.pk}/recover/'
        self.assertEqual(self.client.post(url,d,format='json').status_code,403)
        r=self.client.post(url,d,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.user.pk));self.assertEqual(r.data['state'],'not_recorded');self.assertEqual(r.data['command_digest'],s.digest(d))
    def test_notice_expiry_and_separate_ack_stages(self):
        r=self.cmd('notice',{'text':'공지','priority':2,'expires_at':(timezone.now()+timedelta(minutes=2)).isoformat()});id='notice:'+r['request_id']
        self.cmd('ack_notice',{'notice_id':id,'stage':'received'},0);self.cmd('ack_notice',{'notice_id':id,'stage':'human_ack'},0)
        self.assertEqual(FieldAction.objects.filter(command__action='ack_notice').count(),2)
    def test_device_cannot_claim_human_confirmation(self):
        r=self.cmd('notice',{'text':'공지','priority':2,'expires_at':(timezone.now()+timedelta(minutes=2)).isoformat()});d={'request_id':uid(),'action':'ack_notice','expected_revision':0,'data':{'notice_id':'notice:'+r['request_id'],'stage':'human_ack'}}
        c=APIClient();response=c.post(f'/api/device/events/{self.event.pk}/sources/{self.loc.pk}/field-feed/',d,format='json',HTTP_AUTHORIZATION='Device '+self.token);self.assertEqual(response.status_code,403)
    def test_audio_write_credential_cannot_read_teacher_feed(self):
        c=APIClient();r=c.get(f'/api/device/events/{self.event.pk}/sources/{self.audio.pk}/field-feed/',HTTP_AUTHORIZATION='Device '+self.atoken);self.assertEqual(r.status_code,403)
    def test_raw_read_audited_and_idempotent(self):
        self.post(self.packet());p=FieldPacket.objects.get();url=f'/api/field/events/{self.event.pk}/packets/{p.pk}/read/';d={'request_id':uid(),'reason':'합성 검증'}
        for _ in range(2):self.assertEqual(self.client.post(url,d,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.user.pk)).status_code,200)
        self.assertEqual(FieldAction.objects.filter(command__action='read_packet').count(),1)
    def test_location_zone_accuracy(self):
        self.cmd('publish_plan',{'title':'이동','place':'공원','instructions':'함께 이동','due_at':None,'zone':{'lat':37.5,'lon':127.1,'radius_m':50}})
        p=self.packet();p['payload']['lat']=37.51;self.post(p);self.assertTrue(any(n['kind']=='outside_candidate' for n in s.notices(self.event,self.user)))
    def test_partial_ai_records_stay_manual(self):
        self.cmd('annotation',{'topic':'assistant_request','member_id':None,'evidence_id':None,'confirmed':False,'note':'누가 미복귀인가?'})
        r=self.client.get(f'/api/field/events/{self.event.pk}/snapshot/');self.assertEqual(r.data['ai_state'],'not_connected')
    def test_history_pagination(self):
        r=self.client.get(f'/api/field/events/{self.event.pk}/history/?before=oops');self.assertEqual(r.status_code,400)
    def test_existing_attribution_cannot_rebind(self):
        with self.assertRaises(s.Conflict):self.cmd('start_session',{'session_id':uid(),'label':'other','sources':[str(self.loc.pk)]})
