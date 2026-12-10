import uuid
from django.test import TestCase
from django.core.management.base import CommandError
from django.utils import timezone
from observations.models import Event
from django.contrib.auth import get_user_model
from gatherings.models import EventState
from .queue_proof75 import verified_counts,last_verified
from fieldops.models import FieldAction

class QueueProofTests(TestCase):
    def setUp(self):
        self.event=Event.objects.create(name='Synthetic queue',owner=get_user_model().objects.create_user('synth-owner75'))
        EventState.objects.create(event=self.event,ended_at=timezone.now())
        self.m={'event_id':str(self.event.pk),'receipts':[],'pending':0,'all_participating_devices_read':True}
    def test_missing_evidence_is_unknown(self):
        self.assertIsNone(last_verified(self.event))
        for update in ({'event_id':str(uuid.uuid4())},{'all_participating_devices_read':False},{'pending':False},{'receipts':[['fake','audio','00']]}):
            with self.assertRaises(CommandError):verified_counts(self.event,dict(self.m,**update))
    def test_counts_need_matching_server_fingerprint(self):
        result=verified_counts(self.event,dict(self.m,pending=3))
        def save(data):FieldAction.objects.create(event=self.event,actor=self.event.owner,request_id=uuid.uuid4(),digest=result['digest'],command={'action':'demo75_queue_reconciliation'},result=data)
        save(result);self.assertEqual(last_verified(self.event)['pending'],3)
        save(dict(result,digest='f'*64));self.assertIsNone(last_verified(self.event))

