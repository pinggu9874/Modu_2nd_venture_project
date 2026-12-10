from rest_framework import serializers
from observations.serializers import StrictSerializer


class ResultInput(StrictSerializer):
    # Only trusted local adapters call this contract. No HTTP result-write API.
    schema_version = serializers.ChoiceField(choices=['1.0'])
    request_id = serializers.UUIDField()
    adapter_version = serializers.ChoiceField(choices=['fixture-v1', 'disconnected-v1'])
    state = serializers.ChoiceField(choices=['candidate', 'insufficient', 'failed', 'not_connected'])
    title = serializers.CharField(max_length=120)
    explanation = serializers.CharField(max_length=2000)
    uncertainties = serializers.ListField(child=serializers.ChoiceField(choices=[
        'limited_context', 'input_unavailable', 'media_not_verified', 'adapter_failed', 'model_not_connected']), max_length=10)
    evidence_ids = serializers.ListField(child=serializers.UUIDField(), max_length=20)

    def validate(self, data):
        if len(set(data['evidence_ids'])) != len(data['evidence_ids']):
            raise serializers.ValidationError('Duplicate evidence IDs.')
        if data['state'] == 'candidate' and not data['evidence_ids']:
            raise serializers.ValidationError('A candidate requires evidence references.')
        if data['adapter_version'] == 'disconnected-v1' and data['state'] != 'not_connected':
            raise serializers.ValidationError('Disconnected adapter cannot produce an inference.')
        if data['state'] != 'candidate' and not data['uncertainties']:
            raise serializers.ValidationError('Non-candidate results require an explanation code.')
        return data


class ReviewInput(StrictSerializer):
    request_id = serializers.UUIDField()
    expected_revision = serializers.IntegerField(min_value=0, max_value=100)
    state = serializers.ChoiceField(choices=['reviewing', 'action_recorded', 'dismissed'])
    note = serializers.CharField(max_length=2000, allow_blank=False)
