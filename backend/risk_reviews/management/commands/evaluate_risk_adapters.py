"""Pure contract scenarios, no persistent records or model accuracy claims."""
import json
from django.core.management.base import BaseCommand, CommandError
from risk_reviews.adapters import InputRef, FixtureAdapter, DisconnectedAdapter


class Command(BaseCommand):
    def handle(self,*args,**options):
        ready=(InputRef('fixture-source','fixture-observation',()),)
        cases=[('disconnected-empty',DisconnectedAdapter(),(), 'not_connected'),
               ('disconnected-ready',DisconnectedAdapter(),ready,'not_connected'),
               ('fixture-candidate',FixtureAdapter('candidate'),ready,'candidate'),
               ('fixture-failure',FixtureAdapter('failure'),ready,'failed'),
               ('fixture-empty',FixtureAdapter('candidate'),(),'insufficient')]
        for reason in ['no_observation','stale','input_error','media_not_verified','clock_skew','source_disabled']:
            cases.append(('fixture-'+reason,FixtureAdapter('candidate'),(InputRef('fixture-source',None if reason=='no_observation' else 'fixture-observation',(reason,)),),'insufficient'))
        cases.append(('fixture-mixed',FixtureAdapter('candidate'),ready+(InputRef('missing',None,('no_observation',)),),'insufficient'))
        results=[]
        for name,adapter,inputs,expected in cases:
            actual=adapter.evaluate(inputs).state
            results.append({'case':name,'expected':expected,'actual':actual,'pass':actual==expected})
        self.stdout.write(json.dumps({'scope':'software contract only; no real model or training data','cases':results,'success':all(x['pass'] for x in results)},ensure_ascii=False))
        if not all(x['pass'] for x in results):raise CommandError('Contract evaluation failed.')
