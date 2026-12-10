from django.test import override_settings
from django.utils import timezone
from .test_offline import OfflineTests
from .models import OfflineRecord

class QuarantineLimits(OfflineTests):
    @override_settings(OFFLINE_QUARANTINE_EVENT_PACKETS=1)
    def test_refuse_second_quarantine_and_replay_exact_first(self):
        self.policy(location=10)
        grant=self.issue()
        self.cred.revoked_at=timezone.now()
        self.cred.save()
        first=self.make(grant)
        confirmed=self.deposit(grant,first)
        self.assertEqual(confirmed.status_code,201)
        self.assertEqual(self.deposit(grant,self.make(grant)).status_code,409)
        self.assertEqual(self.deposit(grant,first).data,confirmed.data)
        self.assertEqual(OfflineRecord.objects.count(),1)

    @override_settings(OFFLINE_QUARANTINE_EVENT_PACKETS=1)
    def test_quarantine_full_keeps_other_events_independent(self):
        from observations.models import Event, Source
        from observations.device_auth import issue_credential
        from .tests import uid

        for index in range(2):
            if index:
                self.event = Event.objects.create(owner=self.user, name='independent quota')
                self.loc = Source.objects.create(event=self.event, device_label='GPS 2',
                                                 kind='smartphone', modality='location')
                self.session = uid()
                self.cmd('start_session', {'session_id': self.session, 'label': 'isolated',
                                           'sources': [str(self.loc.pk)]})
                self.cred, self.token, _ = issue_credential(self.loc.pk, self.user,
                                                            {'request_id': uid(), 'label': 'second'})
            self.assertEqual(self.policy(location=10).status_code, 200)
            ticket = self.issue()
            self.cred.revoked_at = timezone.now()
            self.cred.save()
            body = self.make(ticket)
            accepted = self.deposit(ticket, body)
            self.assertEqual(accepted.status_code, 201, accepted.data)
            self.assertEqual(accepted.data['disposition'], 'quarantined')
            refused = self.deposit(ticket, self.make(ticket))
            self.assertEqual(refused.status_code, 409)
            self.assertEqual(self.deposit(ticket, body).data, accepted.data)
        self.assertEqual(OfflineRecord.objects.count(), 2)
