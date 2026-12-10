from django.test import TestCase
from rest_framework.test import APIClient
from . import tests as fx
from .models import FieldAction
from .profiles import SIZES,MIB,selected

class Profiles(TestCase):
    setUp=fx.FieldTests.setUp
    cmd=fx.FieldTests.cmd
    packet=fx.FieldTests.packet
    def choose(self,mib,user=None):
        c=APIClient();c.force_login(user or self.user)
        return c.post(f'/api/field/events/{self.event.pk}/storage-profile/',{'mib':mib},format='multipart')
    def request_start(self,mib,free,rid=None):
        return APIClient().post(f'/api/device/events/{self.event.pk}/sources/{self.loc.pk}/storage-start/',
            {'request_id':rid or fx.uid(),'session_id':self.session,'mib':mib,'free_bytes':free},
            format='json',HTTP_AUTHORIZATION='Device '+self.token)
    def test_all_choices_and_audit(self):
        self.assertEqual(selected(self.event)['mib'],256)
        for size in SIZES:
            self.assertEqual(self.choose(size).status_code,200);state=selected(self.event)
            self.assertEqual(state['mib'],size);self.assertEqual(state['selected_by'],self.user.pk);self.assertTrue(state['selected_at'])
            res=self.request_start(size,(size+1024)*MIB-1);self.assertEqual(res.status_code,409)
            self.assertFalse(FieldAction.objects.filter(command__action='device_storage_start').exists())
        self.assertEqual(self.choose(1024).status_code,400)
        self.assertEqual(self.choose(512,self.student).status_code,403)
        rid=fx.uid();r=self.request_start(3072,4*1024*MIB,rid);self.assertEqual(r.status_code,200)
        self.assertEqual(self.request_start(3072,4*1024*MIB,rid).data,r.data)
        self.assertEqual(self.choose(512).status_code,409)
    def test_outside_preparation_denied(self):
        self.cmd('set_mode',{'mode':'moving'});self.assertEqual(self.choose(3072).status_code,409)
    def test_stale_profile_rejected_and_sufficient_default(self):
        self.assertEqual(self.request_start(3072,10000*MIB).status_code,409)
        self.assertEqual(self.request_start(256,1280*MIB).status_code,200)

    def test_large_profile_rejects_unarmed_client_but_preserves_retry(self):
        self.assertEqual(self.choose(3072).status_code,200)
        url=f'/api/device/events/{self.event.pk}/sources/{self.loc.pk}/field-packets/'
        c=APIClient();c.credentials(HTTP_AUTHORIZATION='Device '+self.token)
        body=self.packet()
        self.assertEqual(c.post(url,body,format='json').status_code,409)
        self.assertEqual(self.request_start(3072,4096*MIB).status_code,200)
        receipt=c.post(url,body,format='json')
        self.assertEqual(receipt.status_code,200)
        self.assertEqual(c.post(url,body,format='json').data,receipt.data)
