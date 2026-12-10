import json
from datetime import timedelta
from django.utils import timezone
from .tests import FieldWorkTests, uid
from .models import StudentSample

class StudentClockContract(FieldWorkTests):
    def anchored(self, share, skew=0, delta=5, rtt=2):
        body = self.sample(share, observed=timezone.now()+timedelta(minutes=skew))
        self.client.force_authenticate(self.student)
        feed = self.client.get(self.base+'shares/'+share['id']+'/feed/', {'boot':body['boot_id'], 'mono':100})
        self.assertEqual(feed.status_code,200)
        body.update(monotonic_ms=100+delta,clock={'ticket':feed.data['student_clock'], 'rtt_ms':rtt})
        return body

    def test_signed_mono_tracks_both_skews(self):
        share,_=self.start()
        for n in (-10,10):
            body=self.anchored(share,n)
            self.assertEqual(self.send(share,body)['disposition'],'accepted')
            row=StudentSample.objects.get(request_id=body['request_id'])
            self.assertLess(abs((timezone.now()-row.observed_at).total_seconds()),2)

    def test_boot_actor_and_signature_bound(self):
        share,_=self.start()
        body=self.anchored(share)
        foreign={**body,'boot_id':uid()}
        self.send(share,foreign,expected=400)
        body['clock']['ticket']+='X'
        self.send(share,body,expected=400)
        self.assertEqual(StudentSample.objects.count(),0)

    def test_pre_cutoff_can_deposit_after_revoke_but_cannot_read_feed(self):
        import time
        share,_=self.start()
        body=self.anchored(share,10,delta=3,rtt=1)
        time.sleep(.04)
        self.member.active=False
        self.member.save(update_fields=['active'])
        p=self.send(share,body)
        self.assertEqual(p['disposition'],'accepted')
        self.assertEqual(self.send(share,body)['packet_id'],p['packet_id'])
        # Use the committed cutoff. Scheduler pauses can exceed the old fixed 120 ms gap.
        from django.core import signing
        from . import sharing,student_clock
        from .models import StudentShare
        import math
        anchor=signing.loads(body['clock']['ticket'],salt=student_clock.SALT)
        revoked,reason=sharing.cutoff(StudentShare.objects.get(pk=share['id']))
        self.assertEqual(reason,'student_authority_revoked')
        anchor_time=timezone.datetime.fromisoformat(anchor['server'])
        post_cutoff=anchor['mono']+math.ceil((revoked-anchor_time).total_seconds()*1000)+body['clock']['rtt_ms']+2
        after={**body,'request_id':uid(),'sequence':33,'monotonic_ms':post_cutoff}
        self.assertEqual(self.send(share,after)['disposition'],'quarantined')
        self.assertEqual(StudentSample.objects.count(),2)
        self.client.force_authenticate(self.student)
        self.assertEqual(self.client.get(self.base+'shares/'+share['id']+'/feed/').status_code,404)
        self.member.active=True
        self.member.save(update_fields=['active'])
        self.assertFalse(self.client.get(self.base+'shares/'+share['id']+'/feed/').data['allowed'])
        self.post('shares/'+share['id']+'/samples',{**after,'request_id':uid(),'sequence':34},self.other,expected=404)

