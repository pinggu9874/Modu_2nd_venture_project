import hashlib,json,uuid
from django.test import TransactionTestCase,override_settings
from django.core.management import call_command
from . import tests as fixtures
from .models import StudentSample
from gatherings.models import EventState
from django.utils import timezone

class StudentBatchContract71(TransactionTestCase):
    setUp=fixtures.FieldWorkTests.setUp
    post=fixtures.FieldWorkTests.post
    start=fixtures.FieldWorkTests.start
    sample=fixtures.FieldWorkTests.sample
    send=fixtures.FieldWorkTests.send

    def batch(self,share,packets,actor=None,expect=200):
        user=actor or self.student
        self.client.force_authenticate(user)
        wires=[p if isinstance(p,str) else json.dumps(p,ensure_ascii=False,separators=(',',':')) for p in packets]
        raw=json.dumps({'packets':wires},ensure_ascii=False,separators=(',',':')).encode()
        response=self.client.generic('POST',self.base+'shares/'+share['id']+'/samples-batch/',raw,content_type='application/json',HTTP_X_WORKFLOW_ACTOR=str(user.pk))
        self.assertEqual(response.status_code,expect,response.content[:300])
        if expect==200:
            self.assertEqual(response.data['wire_sha256'],hashlib.sha256(raw).hexdigest())
            self.assertEqual(len(response.data['receipts']),len(packets))
        return response.data

    def test_quota_denial_rolls_back_staged_pcm_and_keeps_prior_receipt(self):
        from fieldops.models import StorageUsage
        share, _ = self.start()
        first = self.sample(share, 0, 'audio')
        prior = self.batch(share, [first])['receipts'][0]
        original = StudentSample.objects.get(request_id=first['request_id'])
        counters = list(StorageUsage.objects.order_by('scope').values_list('scope','field_bytes','field_packets'))
        inputs = [first] + [self.sample(share, n, 'audio') for n in (1, 2)]
        with override_settings(FIELD_STORAGE_LIMIT_BYTES=1):
            replay, *rejected = self.batch(share, inputs)['receipts']
        self.assertEqual(replay, prior)
        self.assertEqual([r['code'] for r in rejected], ['storage_full_preserve_pending'] * 2)
        self.assertEqual(StudentSample.objects.count(), 1)
        self.assertEqual(bytes(StudentSample.objects.get().pcm_bytes), bytes(original.pcm_bytes))
        self.assertEqual(list(StorageUsage.objects.order_by('scope').values_list('scope','field_bytes','field_packets')), counters)
        accepted = self.batch(share, inputs)['receipts']
        self.assertEqual(accepted[0], prior)
        self.assertTrue(all(r['status']=='received' for r in accepted))
        self.assertEqual(StudentSample.objects.count(), 3)

    def test_16_audio_receipts_are_individual_and_replay_single(self):
        share,_=self.start()
        packets=[self.sample(share,n,'audio') for n in range(16)]
        result=self.batch(share,packets)
        self.assertEqual(StudentSample.objects.count(),16)
        self.assertTrue(all(r['status']=='received' and r['disposition']=='accepted' for r in result['receipts']))
        retried=self.batch(share,list(reversed(packets)))
        self.assertEqual({r['packet_id'] for r in result['receipts']},{r['packet_id'] for r in retried['receipts']})
        one=self.send(share,packets[0])
        self.assertEqual(one['packet_id'],result['receipts'][0]['packet_id'])
        call_command('check_storage_usage')

    def test_invalid_peer_is_isolated(self):
        share,_=self.start()
        good=[self.sample(share,n,'audio') for n in range(3)]
        result=self.batch(share,[good[0],'[1,2]',good[1],good[2]])
        self.assertEqual([r['status'] for r in result['receipts']],['received','rejected','received','received'])
        self.assertEqual(StudentSample.objects.count(),3)

    def test_conflicting_request_and_sequence_preserve_original(self):
        share,_=self.start()
        original=self.sample(share,1,'audio')
        self.batch(share,[original])
        changed={**original,'monotonic_ms':555}
        collision={**original,'request_id':str(uuid.uuid4())}
        final=self.sample(share,2,'audio')
        result=self.batch(share,[changed,collision,final])
        self.assertEqual([r['status'] for r in result['receipts']],['rejected','rejected','received'])
        self.assertEqual(StudentSample.objects.count(),2)

    def test_foreign_owner_and_limit(self):
        share,_=self.start()
        self.batch(share,[self.sample(share,1,'audio')],self.other,404)
        self.batch(share,[self.sample(share,n,'audio') for n in range(17)],expect=400)
        self.assertFalse(StudentSample.objects.exists())

    def test_late_items_get_quarantine_receipts(self):
        share,_=self.start()
        before=self.sample(share,1,'audio')
        EventState.objects.update_or_create(event=self.event,defaults={'ended_at':timezone.now()})
        after=self.sample(share,2,'audio')
        result=self.batch(share,[before,after])
        self.assertEqual([r['disposition'] for r in result['receipts']],['accepted','quarantined'])

    def test_full_store_does_not_erase_accepted_peer(self):
        share,_=self.start()
        previous=self.sample(share,1,'audio')
        self.batch(share,[previous])
        with override_settings(TOTAL_STORAGE_LIMIT_BYTES=1):
            result=self.batch(share,[previous,self.sample(share,2,'audio')])
        self.assertEqual([r['status'] for r in result['receipts']],['received','rejected'])
        self.assertEqual(StudentSample.objects.count(),1)


    def test_real_session_csrf_large_wire_and_lost_response(self):
        from rest_framework.test import APIClient
        from django.utils.crypto import get_random_string
        share, _ = self.start()
        api = APIClient(enforce_csrf_checks=True)
        api.force_login(self.student)
        csrf = get_random_string(32)
        api.cookies['csrftoken'] = csrf
        packets = [self.sample(share, n, 'audio') for n in range(16)]
        wire = json.dumps({'packets': [json.dumps(p) for p in packets]}).encode()
        self.assertGreater(len(wire), 32768)
        path = self.base + 'shares/' + share['id'] + '/samples-batch/'
        for _ in range(2):
            response = api.generic('POST', path, wire, content_type='application/json',
                                   HTTP_X_CSRFTOKEN=csrf, HTTP_X_WORKFLOW_ACTOR=str(self.student.pk))
            self.assertEqual(response.status_code, 200, response.content[:140])
            self.assertEqual(response.data['wire_sha256'], hashlib.sha256(wire).hexdigest())
            self.assertEqual(len(response.data['receipts']), 16)
        self.assertEqual(StudentSample.objects.count(), 16)
        denied = api.generic('POST', path, wire, content_type='application/json',
                             HTTP_X_WORKFLOW_ACTOR=str(self.student.pk))
        self.assertEqual(denied.status_code, 403)
