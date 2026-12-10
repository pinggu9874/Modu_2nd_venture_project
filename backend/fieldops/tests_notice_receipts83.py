import copy,uuid
from django.test import TestCase
from django.utils import timezone
from rest_framework.test import APIClient
from observations.models import Source
from gatherings.models import EventState
from . import tests as fixture
from .models import ChannelBinding,FieldAction

class NoticeReadback(TestCase):
    setUp=fixture.FieldTests.setUp
    cmd=fixture.FieldTests.cmd
    packet=fixture.FieldTests.packet
    post=fixture.FieldTests.post

    def prepare(self):
        self.url=f'/api/device/events/{self.event.pk}/sources/{self.loc.pk}/field-feed/'
        self.auth={'HTTP_AUTHORIZATION':'Device '+self.token}
        feed=APIClient().get(self.url,**self.auth)
        notice=next(r for r in feed.data['notices'] if r['id'].endswith(':location_stale'))
        self.body={'request_id':str(uuid.uuid4()),'action':'ack_notice','expected_revision':0,'data':{'notice_id':notice['id'],'stage':'received'}}
        self.query={'lookup_notice_receipt':{'session_id':self.session,'command':self.body}}

    def send(self,v):
        return APIClient().post(self.url,v,format='json',**self.auth)

    def test_expired_notice_returns_checked_absence_without_creating_receipt(self):
        self.prepare();self.assertEqual(self.post(self.packet()).status_code,200)
        rejected=self.send(self.body)
        self.assertEqual(rejected.status_code,409)
        for _ in range(2):
            lookup=self.send(self.query)
            self.assertEqual(lookup.status_code,200)
            self.assertEqual(lookup.data['state'],'no_matching_receipt')
            self.assertIsNone(lookup.data['receipt'])
        self.assertFalse(FieldAction.objects.filter(request_id=self.body['request_id']).exists())

    def test_exact_committed_ack_after_closure_and_lost_response(self):
        self.prepare()
        original=self.send(self.body)
        self.assertEqual(original.status_code,200)
        EventState.objects.create(event=self.event,ended_at=timezone.now())
        found=self.send(self.query)
        self.assertEqual(found.data['receipt'],original.data)
        self.assertEqual(found.data['state'],'received')
        self.assertEqual(str(self.loc.pk),found.data['source_id'])
        self.assertEqual(FieldAction.objects.filter(request_id=self.body['request_id']).count(),1)

    def test_overlap_cannot_recover_old_result(self):
        self.prepare()
        src=Source.objects.create(event=self.event,kind='smartphone',modality='location',device_label='synthetic alternate')
        ChannelBinding.objects.create(source=src,session_id=self.session)
        self.assertEqual(self.send(self.body).status_code,200)
        uncertain=self.send(self.query)
        self.assertEqual(uncertain.data['state'],'ambiguous_scope')
        self.assertIsNone(uncertain.data['receipt'])

    def test_changed_body_or_wrong_session_fails_closed(self):
        self.prepare();self.assertEqual(self.send(self.body).status_code,200)
        swapped=copy.deepcopy(self.query)
        swapped['lookup_notice_receipt']['command']['data']['stage']='output_reported'
        self.assertEqual(self.send(swapped).status_code,409)
        swapped=copy.deepcopy(self.query);swapped['lookup_notice_receipt']['session_id']=str(uuid.uuid4())
        self.assertEqual(self.send(swapped).status_code,403)
        self.query['lookup_notice_receipt']['command']['data']['stage']='human_ack'
        self.assertEqual(self.send(self.query).status_code,403)

    def test_revocation_prevents_lookup(self):
        self.prepare();self.assertEqual(self.send(self.body).status_code,200)
        self.cred.revoked_at=timezone.now();self.cred.save()
        self.assertEqual(self.send(self.query).status_code,401)
