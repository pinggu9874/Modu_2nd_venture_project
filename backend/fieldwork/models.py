import uuid
from django.conf import settings
from django.db import models
from django.utils import timezone


class WorkItem(models.Model):
    """Human proposals, evidence reviews, and explicitly typed factual queries."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT)
    creator = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    kind = models.CharField(max_length=24)
    revision = models.PositiveIntegerField(default=1)
    state = models.CharField(max_length=24)
    data = models.JSONField()
    result = models.JSONField(default=dict)
    created_at = models.DateTimeField(default=timezone.now)
    updated_at = models.DateTimeField(default=timezone.now)

    class Meta:
        constraints = [
            models.CheckConstraint(condition=models.Q(kind__in=[
                'voice_command', 'assistant_query', 'speaker', 'risk_candidate', 'activity_candidate',
            ]), name='work_kind_supported'),
            models.CheckConstraint(condition=models.Q(state__in=[
                'proposed', 'unidentified', 'candidate', 'confirmed', 'executed', 'answered',
                'waiting_for_ai', 'cancelled',
            ]), name='work_state_supported'),
            models.CheckConstraint(condition=models.Q(revision__gte=1), name='work_revision_positive'),
        ]
        indexes = [models.Index(fields=['event', 'kind', '-updated_at'], name='work_event_kind_time')]


class StudentShare(models.Model):
    """A student's accepted, time-limited request. It never authorizes an SOS decision."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT)
    request = models.ForeignKey('fieldops.FieldAction', on_delete=models.PROTECT)
    member = models.ForeignKey('gatherings.Membership', on_delete=models.PROTECT)
    created_at = models.DateTimeField(default=timezone.now)
    expires_at = models.DateTimeField()
    stopped_at = models.DateTimeField(null=True)
    stopped_by = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT, null=True, related_name='+')
    stop_reason = models.CharField(max_length=48, blank=True)
    channels = models.JSONField()
    revision = models.PositiveIntegerField(default=1)

    class Meta:
        constraints = [
            models.UniqueConstraint(fields=['request', 'member'], name='share_request_member'),
            models.CheckConstraint(condition=models.Q(expires_at__gt=models.F('created_at')), name='share_expiry_after_start'),
            models.CheckConstraint(condition=(
                models.Q(stopped_at__isnull=True, stopped_by__isnull=True, stop_reason='') |
                models.Q(stopped_at__isnull=False, stopped_by__isnull=False) & ~models.Q(stop_reason='')
            ), name='share_stop_actor_pair'),
        ]
        indexes = [models.Index(fields=['event', 'member', '-created_at'], name='share_event_member_time')]


class StudentSample(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    share = models.ForeignKey(StudentShare, on_delete=models.PROTECT)
    request_id = models.UUIDField()
    boot_id = models.UUIDField()
    sequence = models.PositiveBigIntegerField()
    monotonic_ms = models.PositiveBigIntegerField()
    device_observed_at = models.DateTimeField(null=True)
    clock_uncertainty_ms = models.PositiveIntegerField(null=True)
    observed_at = models.DateTimeField()
    received_at = models.DateTimeField(default=timezone.now)
    kind = models.CharField(max_length=12)
    pcm_bytes = models.BinaryField(null=True, editable=False)
    payload = models.JSONField()
    digest = models.CharField(max_length=64)
    wire_sha256 = models.CharField(max_length=64)
    size = models.PositiveIntegerField()
    disposition = models.CharField(max_length=16)
    reason = models.CharField(max_length=48, blank=True)

    class Meta:
        constraints = [
            models.UniqueConstraint(fields=['share', 'request_id'], name='share_sample_request'),
            models.UniqueConstraint(fields=['share', 'boot_id', 'sequence'], name='share_sample_sequence'),
            models.CheckConstraint(condition=models.Q(kind__in=['audio', 'location', 'status']), name='share_sample_kind'),
            models.CheckConstraint(condition=models.Q(disposition__in=['accepted', 'quarantined']), name='share_sample_disposition'),
        ]
        indexes = [models.Index(fields=['share', '-observed_at'], name='share_sample_time')]


class WorkReceipt(models.Model):
    """Append-only command history. Includes revision before/after and the exact replay result."""
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT)
    actor = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    request_id = models.UUIDField()
    digest = models.CharField(max_length=64)
    command = models.JSONField()
    item = models.ForeignKey(WorkItem, on_delete=models.PROTECT, null=True)
    share = models.ForeignKey(StudentShare, on_delete=models.PROTECT, null=True)
    before = models.JSONField(default=dict)
    result = models.JSONField()
    committed_at = models.DateTimeField(default=timezone.now)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['actor', 'request_id'], name='work_actor_request')]
        indexes = [models.Index(fields=['event', '-id'], name='work_receipt_event')]
