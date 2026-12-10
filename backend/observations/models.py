import uuid

from django.conf import settings
from django.db import models


class Event(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    owner = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    name = models.CharField(max_length=100)
    created_at = models.DateTimeField(auto_now_add=True)


class Source(models.Model):
    """One event-bound input stream; registration is not hardware attestation."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    event = models.ForeignKey(Event, on_delete=models.PROTECT, related_name='sources')
    device_label = models.CharField(max_length=80)
    kind = models.CharField(max_length=16, choices=[(x, x) for x in ('smartphone', 'meta_glasses', 'development')])
    modality = models.CharField(max_length=16, choices=[(x, x) for x in ('location', 'audio', 'video')])
    subject_ref = models.CharField(max_length=64, blank=True)
    creation_request_id = models.UUIDField(null=True, editable=False)
    enabled = models.BooleanField(default=True)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['event', 'creation_request_id'], name='source_event_creation_unique')]


class DeviceCredential(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    source = models.ForeignKey(Source, on_delete=models.PROTECT, related_name='credentials')
    issuer = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT, related_name='+')
    request_id = models.UUIDField()
    request_digest = models.CharField(max_length=64)
    secret_digest = models.CharField(max_length=64)
    label = models.CharField(max_length=80)
    created_at = models.DateTimeField(auto_now_add=True)
    expires_at = models.DateTimeField()
    revoked_at = models.DateTimeField(null=True)
    revoked_by = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT, null=True, related_name='+')
    revoke_reason = models.CharField(max_length=160, blank=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['source', 'request_id'], name='credential_source_request_unique')]


class Observation(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    source = models.ForeignKey(Source, on_delete=models.PROTECT, related_name='observations')
    producer = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    device_credential = models.ForeignKey(DeviceCredential, on_delete=models.PROTECT, null=True)
    request_id = models.UUIDField()
    fingerprint = models.CharField(max_length=64)
    observed_at = models.DateTimeField(null=True)
    received_at = models.DateTimeField()
    status = models.CharField(max_length=16, choices=[(x, x) for x in ('observed', 'missing', 'error')])
    error_code = models.CharField(max_length=32, blank=True)
    source_confidence = models.FloatField(null=True)
    payload = models.JSONField(null=True)
    # Fixed at receipt: a future-dated input must never become valid merely by waiting.
    clock_skew = models.BooleanField(default=False)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['source', 'request_id'], name='unique_source_request')]
        indexes = [models.Index(fields=['source', '-received_at', '-id'], name='obs_source_received_idx')]


class ReconciliationReceipt(models.Model):
    """Immutable teacher-authorized receipt lookup; never stores submitted raw body."""
    source = models.ForeignKey(Source, on_delete=models.PROTECT)
    actor = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    request_id = models.UUIDField()
    request_digest = models.CharField(max_length=64)
    result = models.JSONField()
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['source', 'actor', 'request_id'], name='reconcile_source_actor_request')]


class DeviceCommandReceipt(models.Model):
    """Exact non-secret command identity; never stores bearer or response body."""
    event = models.ForeignKey(Event, on_delete=models.PROTECT)
    actor = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    request_id = models.UUIDField()
    kind = models.CharField(max_length=8)
    source_id = models.UUIDField(null=True)
    target_id = models.UUIDField(null=True)
    command_digest = models.CharField(max_length=64)
    result_source = models.ForeignKey(Source, on_delete=models.PROTECT)
    result_credential = models.ForeignKey(DeviceCredential, on_delete=models.PROTECT, null=True)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['event', 'request_id'], name='device_command_event_request')]


class MediaChunk(models.Model):
    """Immutable bounded native HEVC packet; no device credential secret is stored."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    source = models.ForeignKey(Source, on_delete=models.PROTECT)
    device_credential = models.ForeignKey(DeviceCredential, on_delete=models.PROTECT)
    stream_id = models.UUIDField()
    sequence = models.PositiveBigIntegerField()
    digest = models.CharField(max_length=64)
    size = models.PositiveIntegerField()
    frames = models.PositiveSmallIntegerField()
    terminal = models.BooleanField(default=False)
    packet = models.BinaryField()
    received_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['source', 'stream_id', 'sequence'], name='media_source_stream_sequence'),
                       models.CheckConstraint(condition=models.Q(size__gte=31, size__lte=524288), name='media_packet_size')]
