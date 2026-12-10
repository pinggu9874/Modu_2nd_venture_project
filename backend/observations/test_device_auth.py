import hashlib
import json
import uuid
from datetime import timedelta
from concurrent.futures import ThreadPoolExecutor
from django.contrib.auth import get_user_model
from django.db import connection, close_old_connections
from django.test import TestCase, TransactionTestCase, Client
from django.utils import timezone
from rest_framework.test import APIClient
from rest_framework.exceptions import AuthenticationFailed
from .models import Event,Source,Observation,DeviceCredential
from .device_auth import issue_credential,revoke_credential,DevicePrincipal,ingest_device
from .serializers import ObservationInput


class Setup:
    def setUp(self):
        self.owner=get_user_model().objects.create_user(username='credential-owner')
        self.other=get_user_model().objects.create_user(username='credential-other')
        self.event=Event.objects.create(owner=self.owner,name='fictional device event')
        self.source=Source.objects.create(event=self.event,device_label='fixture',kind='development',modality='location')
        self.owner_client=APIClient();self.owner_client.force_authenticate(self.owner)
        self.device=APIClient()
        self.base=f'/api/input/events/{self.event.id}/sources/{self.source.id}/credentials/'
        self.url=f'/api/device/events/{self.event.id}/sources/{self.source.id}/observations/'

    def request_data(self,**kw):return dict({'request_id':str(uuid.uuid4()),'label':'fictional device','ttl_minutes':60},**kw)
    def issue(self):
        r=self.owner_client.post(self.base,self.request_data(),format='json');self.assertEqual(r.status_code,201)
        self.credential=r.json()['credential'];self.token=r.json()['token'];self.device.credentials(HTTP_AUTHORIZATION='Device '+self.token)
        return r
    def envelope(self,**kw):return dict({'schema_version':'1.0','request_id':str(uuid.uuid4()),'observed_at':timezone.now().isoformat(),'status':'observed','payload':{'latitude':0,'longitude':0,'accuracy_m':10}},**kw)
    def send(self,data=None):return self.device.post(self.url,data or self.envelope(),format='json')


class DeviceAuthTests(Setup,TestCase):
    def test_issue_returns_secret_once_and_database_contains_only_hash(self):
        data=self.request_data();first=self.owner_client.post(self.base,data,format='json')
        self.assertEqual(first.status_code,201);token=first.json()['token'];row=DeviceCredential.objects.get()
        self.assertEqual(row.secret_digest,hashlib.sha256(token.encode()).hexdigest());self.assertNotIn(token,str(row.__dict__))
        retry=self.owner_client.post(self.base,data,format='json')
        self.assertEqual(retry.status_code,200);self.assertIsNone(retry.json()['token']);self.assertEqual(DeviceCredential.objects.count(),1)
        self.assertIn('no-store',first['Cache-Control'])

    def test_request_conflict_and_active_credential_requires_explicit_rotation(self):
        data=self.request_data();self.owner_client.post(self.base,data,format='json')
        data['label']='changed';self.assertEqual(self.owner_client.post(self.base,data,format='json').status_code,409)
        self.assertEqual(self.owner_client.post(self.base,self.request_data(),format='json').status_code,409)

    def test_valid_device_can_only_write_own_source(self):
        self.issue();response=self.send();self.assertEqual(response.status_code,201)
        row=Observation.objects.get();self.assertEqual(str(row.device_credential_id),self.credential['id'])
        self.assertEqual(row.producer,self.owner);self.assertNotIn('payload',response.json());self.assertEqual(response.json()['risk_state'],'unknown')
        other=Source.objects.create(event=self.event,device_label='other',kind='development',modality='location')
        self.assertEqual(self.device.post(self.url.replace(str(self.source.id),str(other.id)),self.envelope(),format='json').status_code,403)

    def test_other_event_in_path_rejected(self):
        self.issue();event=Event.objects.create(owner=self.owner,name='second')
        self.assertEqual(self.device.post(self.url.replace(str(self.event.id),str(event.id)),self.envelope(),format='json').status_code,404)

    def test_device_token_cannot_read_or_manage_teacher_resources(self):
        self.issue()
        paths=['/api/input/events/',self.base,f'/api/input/events/{self.event.id}/status/',f'/api/risk/events/{self.event.id}/results/']
        for url in paths:self.assertEqual(self.device.get(url).status_code,403)
        self.assertEqual(self.device.post(self.base,self.request_data(),format='json').status_code,403)
        self.assertEqual(self.device.get(self.url).status_code,405)
        self.assertEqual(self.device.patch(self.url,{},format='json').status_code,405)
        self.assertEqual(self.device.post(f'/api/risk/events/{self.event.id}/results/{uuid.uuid4()}/reviews/',{},format='json').status_code,403)

    def test_teacher_session_not_device_authentication(self):
        c=APIClient();c.force_login(self.owner)
        self.assertEqual(c.post(self.url,self.envelope(),format='json').status_code,401)

    def test_invalid_missing_and_malformed_tokens(self):
        self.issue()
        for token in ['', 'Bearer '+self.token,'Device broken','Device '+self.token[:-1]+('A' if self.token[-1]!='A' else 'B'),'Device '+self.token+' extra']:
            self.device.credentials(HTTP_AUTHORIZATION=token)
            r=self.send();self.assertEqual(r.status_code,401);self.assertEqual(r['WWW-Authenticate'],'Device')
        self.assertEqual(Observation.objects.count(),0)

    def test_token_in_query_is_not_accepted(self):
        self.issue();self.device.credentials()
        self.assertEqual(self.device.post(self.url+'?token='+self.token,self.envelope(),format='json').status_code,401)

    def test_expired_and_boundary_rejected(self):
        self.issue();DeviceCredential.objects.filter(id=self.credential['id']).update(expires_at=timezone.now())
        self.assertEqual(self.send().status_code,401)

    def test_expired_credential_can_be_replaced_without_deleting_history(self):
        self.issue();old_id=self.credential['id']
        DeviceCredential.objects.filter(id=old_id).update(expires_at=timezone.now()-timedelta(seconds=1))
        response=self.owner_client.post(self.base,self.request_data(),format='json')
        self.assertEqual(response.status_code,201);self.assertEqual(DeviceCredential.objects.count(),2)
        self.assertEqual(self.send().status_code,401)

    def test_credential_history_bound_does_not_revoke_on_failed_rotation(self):
        self.issue();active=DeviceCredential.objects.get()
        DeviceCredential.objects.bulk_create([DeviceCredential(source=self.source,issuer=self.owner,
            request_id=uuid.uuid4(),request_digest='fixture',secret_digest='fixture',label='historical fixture',
            expires_at=timezone.now()-timedelta(days=1)) for _ in range(99)])
        response=self.owner_client.post(self.base+str(active.id)+'/rotate/',self.request_data(),format='json')
        self.assertEqual(response.status_code,409);active.refresh_from_db();self.assertIsNone(active.revoked_at)
        self.assertEqual(DeviceCredential.objects.count(),100)

    def test_revoke_is_idempotent_and_blocks_even_retry(self):
        self.issue();data=self.envelope();self.assertEqual(self.send(data).status_code,201)
        url=self.base+self.credential['id']+'/revoke/'
        a=self.owner_client.post(url,{'reason':'device lost'},format='json')
        b=self.owner_client.post(url,{'reason':'repeat'},format='json')
        self.assertEqual(a.json(),b.json());self.assertEqual(self.send(data).status_code,401)

    def test_rotation_revokes_old_and_new_can_retry_original_without_reassignment(self):
        self.issue();old_id=self.credential['id'];data=self.envelope();first=self.send(data)
        url=self.base+old_id+'/rotate/';request=self.request_data()
        r=self.owner_client.post(url,request,format='json');self.assertEqual(r.status_code,201)
        self.assertEqual(self.send().status_code,401)
        self.device.credentials(HTTP_AUTHORIZATION='Device '+r.json()['token'])
        retry=self.send(data);self.assertEqual(retry.status_code,200);self.assertEqual(retry.json()['id'],first.json()['id'])
        self.assertEqual(str(Observation.objects.get().device_credential_id),old_id)
        again=self.owner_client.post(url,request,format='json');self.assertEqual(again.status_code,200);self.assertIsNone(again.json()['token'])

    def test_disabled_source_and_inactive_owner_reject(self):
        self.issue();self.source.enabled=False;self.source.save();self.assertEqual(self.send().status_code,401)
        self.source.enabled=True;self.source.save();self.owner.is_active=False;self.owner.save();self.assertEqual(self.send().status_code,401)

    def test_owner_change_invalidates_old_credential(self):
        self.issue();self.event.owner=self.other;self.event.save();self.assertEqual(self.send().status_code,401)

    def test_same_request_retry_and_changed_payload_conflict(self):
        self.issue();data=self.envelope();a=self.send(data);b=self.send(data)
        self.assertEqual(a.status_code,201);self.assertEqual(b.status_code,200);self.assertEqual(a.json()['received_at'],b.json()['received_at'])
        data['payload']['accuracy_m']=50;self.assertEqual(self.send(data).status_code,409);self.assertEqual(Observation.objects.count(),1)

    def test_observation_contract_and_body_bound_preserved(self):
        self.issue()
        self.assertEqual(self.send(self.envelope(producer='spoof')).status_code,400)
        self.assertEqual(self.send(self.envelope(device_credential='spoof')).status_code,400)
        self.assertEqual(self.device.post(self.url,json.dumps(self.envelope())+' '*33000,content_type='application/json').status_code,400)

    def test_credential_metadata_does_not_leak_hash_or_token(self):
        self.issue();r=self.owner_client.get(self.base)
        self.assertNotIn('secret_digest',str(r.json()));self.assertNotIn(self.token,str(r.json()));self.assertNotIn('request_digest',str(r.json()))

    def test_foreign_owner_cannot_issue_revoke_rotate(self):
        self.issue();self.owner_client.force_authenticate(self.other)
        self.assertEqual(self.owner_client.post(self.base,self.request_data(),format='json').status_code,404)
        self.assertEqual(self.owner_client.post(self.base+self.credential['id']+'/rotate/',self.request_data(),format='json').status_code,404)
        self.assertEqual(self.owner_client.post(self.base+self.credential['id']+'/revoke/',{'reason':'x'},format='json').status_code,404)

    def test_teacher_mutations_require_csrf(self):
        self.issue();c=Client(enforce_csrf_checks=True);c.force_login(self.owner)
        for url,data in [(self.base,self.request_data()),(self.base+self.credential['id']+'/revoke/',{'reason':'x'}),(self.base+self.credential['id']+'/rotate/',self.request_data())]:
            self.assertEqual(c.post(url,json.dumps(data),content_type='application/json').status_code,403)

    def test_ttl_and_unknown_field_validation(self):
        for kw in [{'ttl_minutes':0},{'ttl_minutes':1441},{'label':''},{'secret_digest':'spoof'},{'scope':'admin'}]:
            self.assertEqual(self.owner_client.post(self.base,self.request_data(**kw),format='json').status_code,400)

    def test_authentication_is_rechecked_at_ingestion_after_revoke(self):
        self.issue();principal=DevicePrincipal(uuid.UUID(self.credential['id']),self.source.id)
        s=ObservationInput(data=self.envelope(),context={'source':self.source});s.is_valid(raise_exception=True)
        revoke_credential(self.source.id,principal.credential_id,self.owner,{'reason':'revoked after authentication'})
        with self.assertRaises(AuthenticationFailed):ingest_device(principal,self.event.id,self.source.id,s.validated_data)
        self.assertEqual(Observation.objects.count(),0)


class CredentialConcurrencyTests(Setup,TransactionTestCase):
    def test_concurrent_identical_issue_returns_secret_only_once(self):
        data=self.request_data()
        def worker(_):
            close_old_connections()
            try:
                row,token,created=issue_credential(self.source.id,self.owner,data)
                return str(row.id),bool(token),created
            finally:connection.close()
        with ThreadPoolExecutor(max_workers=2) as pool:rows=list(pool.map(worker,range(2)))
        self.assertEqual(len({r[0] for r in rows}),1);self.assertEqual(sum(r[1] for r in rows),1);self.assertEqual(DeviceCredential.objects.count(),1)

    def test_concurrent_ingest_and_revoke_serializes(self):
        row,_,_=issue_credential(self.source.id,self.owner,self.request_data())
        principal=DevicePrincipal(row.id,self.source.id)
        s=ObservationInput(data=self.envelope(),context={'source':self.source});s.is_valid(raise_exception=True)
        def worker(action):
            close_old_connections()
            try:
                if action=='revoke':revoke_credential(self.source.id,row.id,self.owner,{'reason':'race test'});return 'revoked'
                try:ingest_device(principal,self.event.id,self.source.id,s.validated_data);return 'stored'
                except AuthenticationFailed:return 'denied'
            finally:connection.close()
        with ThreadPoolExecutor(max_workers=2) as pool:out=list(pool.map(worker,['ingest','revoke']))
        self.assertIn('revoked',out)
        with self.assertRaises(AuthenticationFailed):ingest_device(principal,self.event.id,self.source.id,s.validated_data)
        self.assertLessEqual(Observation.objects.count(),1)
