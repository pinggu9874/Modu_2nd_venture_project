from datetime import timedelta
from unittest.mock import patch

from django.db import connection
from django.test import TestCase
from django.test.utils import CaptureQueriesContext
from django.utils import timezone
from observations.models import Source
from gatherings.models import EventState
from . import services
from .models import ChannelBinding, OfflineRecord
from .tests import FieldTests, uid


class BoundedLocations(TestCase):
    setUp = FieldTests.setUp
    cmd = FieldTests.cmd
    packet = FieldTests.packet
    post = FieldTests.post

    def test_bulk_results_preserve_receipt_and_field_semantics(self):
        observed = timezone.now()-timedelta(seconds=20)
        packet = self.packet(observed_at=observed.isoformat())
        self.assertEqual(self.post(packet).status_code,200)
        original = services.locations(self.event)[0]
        self.assertEqual(original['position'],packet['payload'])
        def late(offset,session,disposition):
            return OfflineRecord.objects.create(event=self.event,source=self.loc,session_id=session,channel='location',
                measured=observed+timedelta(seconds=offset),disposition=disposition,payload={'payload':{'lat':1,'lon':2,'accuracy_m':3}},
                size=4,digest='a'*64,reason='fixture')
        late(18,uid(),'verified_offline')
        late(16,self.session,'quarantined')
        late(0,self.session,'verified_offline')
        self.assertEqual(services.locations(self.event)[0]['packet_id'],original['packet_id'])
        winner=late(5,self.session,'verified_offline')
        at=observed+timedelta(seconds=36)
        with patch('fieldops.services.timezone.now',return_value=at):
            result=services.locations(self.event)[0]
        self.assertEqual(result['packet_id'],str(winner.pk))
        self.assertEqual(result['age_seconds'],31)
        self.assertTrue(result['stale'])
        self.assertTrue(result['collecting'])
        EventState.objects.create(event=self.event,ended_at=at)
        self.assertFalse(services.locations(self.event)[0]['collecting'])

    def test_eight_empty_sources_do_not_add_round_trips(self):
        with CaptureQueriesContext(connection) as single:
            first=services.locations(self.event)
        for index in range(7):
            src=Source.objects.create(event=self.event,kind='smartphone',modality='location',device_label=f'fixture-{index}')
            ChannelBinding.objects.create(source=src,session_id=self.session)
        with CaptureQueriesContext(connection) as many:
            result=services.locations(self.event)
        self.assertEqual(len(result),8)
        self.assertEqual(len(single),len(many))
        self.assertEqual({row['source_id'] for row in first}&{row['source_id'] for row in result},{str(self.loc.pk)})
        self.assertTrue(all(row['position'] is None and row['stale'] for row in result))
