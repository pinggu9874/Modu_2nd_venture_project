import uuid
from datetime import timedelta
from concurrent.futures import ThreadPoolExecutor
from django.db import close_old_connections, connection
from django.http import Http404
from django.test import TestCase, TransactionTestCase
from rest_framework.exceptions import ValidationError
from observations.models import Event, Source
from observations.services import Conflict
from .models import AdapterRun, RiskResult
from .runner import run_adapter, run_json
from .tests import Setup


class AdapterTests(Setup,TestCase):
    def run_input(self,**kw):
        return dict({'request_id':str(uuid.uuid4()),'source_ids':[str(self.source.id)],'mode':'fixture','scenario':'candidate'},**kw)

    def run_it(self,**kw):return run_adapter(self.event.id,self.owner,self.run_input(**kw))[0]

    def test_fresh_fixture_candidate_has_exact_observation(self):
        run=self.run_it()
        self.assertEqual(run.result.state,'candidate');self.assertEqual(run.mode,'fixture')
        self.assertEqual(run.selected_inputs[0]['observation_id'],str(self.observation.id))
        self.assertEqual(run.result.evidence.get().observation_id,self.observation.id)
        self.assertFalse(run_json(run)['model_connected'])

    def test_default_disconnected_never_returns_candidate(self):
        run,_=run_adapter(self.event.id,self.owner,{'request_id':str(uuid.uuid4()),'source_ids':[]})
        self.assertEqual(run.result.state,'not_connected');self.assertEqual(run.mode,'disconnected')

    def test_latest_receipt_not_latest_observation_time(self):
        latest=self.observe(age=999)
        # A fast Windows/SQLite fixture can receive both rows in the same clock tick.
        # This test concerns distinct receipt times, not the existing UUID tie-breaker.
        latest.received_at=self.observation.received_at+timedelta(milliseconds=1)
        latest.save(update_fields=['received_at'])
        run=self.run_it()
        self.assertEqual(run.selected_inputs[0]['observation_id'],str(latest.id));self.assertEqual(run.result.state,'insufficient')

    def test_missing_source_record_is_explicit(self):
        source=Source.objects.create(event=self.event,device_label='no input',kind='development',modality='location')
        run=self.run_it(source_ids=[str(source.id)])
        self.assertEqual(run.result.state,'insufficient');self.assertIsNone(run.selected_inputs[0]['observation_id'])
        self.assertEqual(run.result.evidence.count(),0)

    def test_media_and_disabled_inputs_block_candidate(self):
        self.source.modality='audio';self.source.save()
        self.assertEqual(self.run_it().result.state,'insufficient')
        self.source.modality='location';self.source.enabled=False;self.source.save()
        self.assertEqual(self.run_it().result.state,'insufficient')

    def test_failure_is_explicit_fixture(self):
        run=self.run_it(scenario='failure');self.assertEqual(run.result.state,'failed')
        self.assertIn('fixture_only',run.result.uncertainties)

    def test_replay_freezes_input_even_after_new_observation(self):
        data=self.run_input();a,_=run_adapter(self.event.id,self.owner,data);self.observe()
        b,created=run_adapter(self.event.id,self.owner,data)
        self.assertFalse(created);self.assertEqual(a.id,b.id);self.assertEqual(a.selected_inputs,b.selected_inputs)
        self.assertEqual(RiskResult.objects.count(),1)

    def test_replay_conflicting_scenario_rejected(self):
        data=self.run_input();run_adapter(self.event.id,self.owner,data);data['scenario']='failure'
        with self.assertRaises(Conflict):run_adapter(self.event.id,self.owner,data)

    def test_source_order_is_canonical_for_retry(self):
        other=Source.objects.create(event=self.event,device_label='two',kind='development',modality='location')
        data=self.run_input(source_ids=[str(self.source.id),str(other.id)])
        a,_=run_adapter(self.event.id,self.owner,data);data['source_ids'].reverse()
        b,created=run_adapter(self.event.id,self.owner,data);self.assertEqual(a.id,b.id);self.assertFalse(created)

    def test_wrong_owner_and_cross_event_sources(self):
        with self.assertRaises(Http404):run_adapter(self.event.id,self.other,self.run_input())
        event=Event.objects.create(owner=self.owner,name='foreign')
        source=Source.objects.create(event=event,device_label='foreign',kind='development',modality='location')
        with self.assertRaises(ValidationError):self.run_it(source_ids=[str(source.id)])
        self.assertEqual(AdapterRun.objects.count(),0)

    def test_fixture_real_source_rejected(self):
        self.source.kind='smartphone';self.source.save()
        with self.assertRaises(ValidationError):self.run_it()
        self.assertEqual(RiskResult.objects.count(),0)

    def test_envelope_validation(self):
        for kw in [{'mode':'real'},{'scenario':'none'},{'source_ids':[]},{'source_ids':[str(self.source.id)]*2},
                   {'source_ids':[str(uuid.uuid4()) for _ in range(21)]},{'prompt':'spoof'},
                   {'mode':'disconnected','scenario':'candidate'}]:
            with self.assertRaises(ValidationError):self.run_it(**kw)


class RunConcurrencyTests(Setup,TransactionTestCase):
    def test_same_run_concurrently_creates_one_result(self):
        data={'request_id':str(uuid.uuid4()),'source_ids':[str(self.source.id)],'mode':'fixture','scenario':'candidate'}
        def execute(_):
            close_old_connections()
            try:return run_adapter(self.event.id,self.owner,data)[1]
            finally:connection.close()
        with ThreadPoolExecutor(max_workers=2) as pool:results=list(pool.map(execute,range(2)))
        self.assertCountEqual(results,[True,False]);self.assertEqual(AdapterRun.objects.count(),1);self.assertEqual(RiskResult.objects.count(),1)
