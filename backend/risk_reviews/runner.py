import uuid
from django.db import transaction
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework import serializers
from rest_framework.exceptions import ValidationError
from observations.models import Event, Source
from observations.serializers import StrictSerializer
from observations.services import assess, Conflict
from .adapters import InputRef, FixtureAdapter, DisconnectedAdapter
from .models import AdapterRun
from .services import fingerprint, save_result


class RunInput(StrictSerializer):
    request_id = serializers.UUIDField()
    source_ids = serializers.ListField(child=serializers.UUIDField(), max_length=20)
    mode = serializers.ChoiceField(choices=['disconnected', 'fixture'], default='disconnected')
    scenario = serializers.ChoiceField(choices=['none', 'candidate', 'failure'], default='none')

    def validate(self, data):
        if len(set(data['source_ids'])) != len(data['source_ids']):
            raise serializers.ValidationError('Source IDs must be unique.')
        if data['mode'] == 'disconnected' and data['scenario'] != 'none':
            raise serializers.ValidationError('Disconnected mode cannot run a scenario.')
        if data['mode'] == 'fixture' and (data['scenario'] == 'none' or not data['source_ids']):
            raise serializers.ValidationError('Fixture mode requires an explicit scenario and at least one source.')
        data['source_ids'] = sorted(data['source_ids'], key=str)
        return data


def run_adapter(event_id, actor, envelope):
    serializer = RunInput(data=envelope)
    serializer.is_valid(raise_exception=True)
    data = serializer.validated_data
    digest = fingerprint(data)
    # Local adapters are deterministic and fast. A real remote model requires an
    # asynchronous job boundary, never a network call while these locks are held.
    with transaction.atomic():
        event = get_object_or_404(Event.objects.select_for_update(), id=event_id, owner=actor)
        previous = event.adapter_runs.filter(request_id=data['request_id']).first()
        if previous:
            if previous.fingerprint != digest:
                raise Conflict('Adapter request ID already used with different content.')
            return previous, False
        sources = list(Source.objects.select_for_update().filter(event=event,id__in=data['source_ids']).order_by('id'))
        if len(sources) != len(data['source_ids']):
            raise ValidationError('All selected sources must belong to the owned event.')
        if data['mode'] == 'fixture' and any(s.kind != 'development' for s in sources):
            raise ValidationError('Fixture execution permits development sources only.')
        now = timezone.now()
        snapshots, refs = [], []
        for source in sources:
            row = source.observations.order_by('-received_at', '-id').first()
            assessment = assess(row, source, now)
            snapshots.append({'source_id': str(source.id), 'observation_id': str(row.id) if row else None,
                'device_label':source.device_label, 'modality':source.modality, 'assessment':assessment})
            refs.append(InputRef(str(source.id),str(row.id) if row else None,tuple(assessment['reasons'])))
        adapter = FixtureAdapter(data['scenario']) if data['mode'] == 'fixture' else DisconnectedAdapter()
        output = adapter.evaluate(tuple(refs))
        # Namespace the output ID; callers cannot accidentally reuse the run ID as a result ID.
        result_id = uuid.uuid5(data['request_id'],'student-safety-adapter-result-v1')
        result,_ = save_result(event.id,actor,{'schema_version':'1.0','request_id':str(result_id),
            'adapter_version':adapter.version,'state':output.state,'title':output.title,'explanation':output.explanation,
            'uncertainties':list(output.uncertainties),'evidence_ids':list(output.evidence_ids)})
        run = AdapterRun.objects.create(event=event,actor=actor,request_id=data['request_id'],fingerprint=digest,
            mode=data['mode'],scenario=data['scenario'],selected_inputs=snapshots,result=result,selected_at=now)
        return run, True


def run_json(run):
    return {'id':str(run.id),'request_id':str(run.request_id),'event_id':str(run.event_id),
        'mode':run.mode,'scenario':run.scenario,'selected_at':run.selected_at.isoformat(),
        'created_at':run.created_at.isoformat(),'selected_inputs':run.selected_inputs,
        'result_id':str(run.result_id),'result_state':run.result.state,'model_connected':False}
