import math
from collections.abc import Mapping
from datetime import datetime

from django.utils import timezone
from rest_framework import serializers
from .models import Source


class StrictSerializer(serializers.Serializer):
    def to_internal_value(self, data):
        if not isinstance(data, Mapping):
            raise serializers.ValidationError({'non_field_errors': ['Expected a JSON object.']})
        unknown = set(data) - set(self.fields)
        if unknown:
            raise serializers.ValidationError({'unknown_fields': sorted(unknown)})
        return super().to_internal_value(data)


class FiniteFloat(serializers.FloatField):
    def to_internal_value(self, data):
        if isinstance(data, bool):
            raise serializers.ValidationError('Boolean is not a measurement.')
        value = super().to_internal_value(data)
        if not math.isfinite(value):
            raise serializers.ValidationError('A finite number is required.')
        return value


class AwareTimestamp(serializers.DateTimeField):
    def to_internal_value(self, value):
        try:
            parsed = datetime.fromisoformat(value.replace('Z', '+00:00')) if isinstance(value, str) else value
            if not isinstance(parsed, datetime) or timezone.is_naive(parsed):
                raise ValueError()
        except (ValueError, TypeError, AttributeError):
            raise serializers.ValidationError('Use an ISO-8601 timestamp with timezone.')
        return super().to_internal_value(value)


class EventInput(StrictSerializer):
    name = serializers.CharField(max_length=100)


class SourceInput(StrictSerializer):
    request_id = serializers.UUIDField(required=False)
    device_label = serializers.CharField(max_length=80)
    kind = serializers.ChoiceField(choices=Source._meta.get_field('kind').choices)
    modality = serializers.ChoiceField(choices=Source._meta.get_field('modality').choices)
    subject_ref = serializers.RegexField(r'^[A-Za-z0-9_-]{1,64}$', required=False, default='', allow_blank=True)


class SourceStateInput(StrictSerializer):
    enabled = serializers.BooleanField()


class LocationPayload(StrictSerializer):
    latitude = FiniteFloat(min_value=-90, max_value=90)
    longitude = FiniteFloat(min_value=-180, max_value=180)
    accuracy_m = FiniteFloat(min_value=0, max_value=100000)


class MediaPayload(StrictSerializer):
    # Opaque future artifact identity only. No URLs, paths, base64 or transcripts.
    artifact_id = serializers.UUIDField()
    duration_ms = serializers.IntegerField(min_value=0, max_value=60000)


class ObservationInput(StrictSerializer):
    schema_version = serializers.ChoiceField(choices=['1.0'])
    request_id = serializers.UUIDField()
    observed_at = AwareTimestamp(allow_null=True)
    status = serializers.ChoiceField(choices=['observed', 'missing', 'error'])
    error_code = serializers.ChoiceField(choices=['', 'permission_denied', 'disconnected', 'sensor_unavailable', 'capture_failed', 'unknown'], default='')
    source_confidence = FiniteFloat(min_value=0, max_value=1, allow_null=True, default=None)
    payload = serializers.JSONField(allow_null=True)

    def validate(self, data):
        if data['status'] == 'error' and not data['error_code']:
            raise serializers.ValidationError({'error_code': 'Required for error status.'})
        if data['status'] != 'error' and data['error_code']:
            raise serializers.ValidationError({'error_code': 'Only allowed for error status.'})
        if data['status'] != 'observed':
            if data['payload'] is not None or data['source_confidence'] is not None:
                raise serializers.ValidationError('Missing/error reports must have null payload and confidence.')
        else:
            cls = LocationPayload if self.context['source'].modality == 'location' else MediaPayload
            nested = cls(data=data['payload'])
            nested.is_valid(raise_exception=True)
            data['payload'] = dict(nested.data)
        return data
