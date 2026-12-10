import uuid
from django.conf import settings
from django.db import models


class RiskResult(models.Model):
    """Immutable application result, never a safety/attendance verdict."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT, related_name='risk_results')
    request_id = models.UUIDField()
    fingerprint = models.CharField(max_length=64)
    origin = models.CharField(max_length=24, default='fixture')
    adapter_version = models.CharField(max_length=64)
    state = models.CharField(max_length=24)
    title = models.CharField(max_length=120)
    explanation = models.CharField(max_length=2000)
    uncertainties = models.JSONField(default=list)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['event', 'request_id'], name='risk_event_request_unique')]
        indexes = [models.Index(fields=['event', '-created_at', '-id'], name='risk_event_recent')]


class Evidence(models.Model):
    result = models.ForeignKey(RiskResult, on_delete=models.PROTECT, related_name='evidence')
    observation = models.ForeignKey('observations.Observation', on_delete=models.PROTECT)
    snapshot = models.JSONField()

    class Meta:
        constraints = [models.UniqueConstraint(fields=['result', 'observation'], name='risk_evidence_unique')]


class TeacherReview(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    result = models.ForeignKey(RiskResult, on_delete=models.PROTECT, related_name='reviews')
    actor = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    request_id = models.UUIDField()
    fingerprint = models.CharField(max_length=64)
    revision = models.PositiveIntegerField()
    state = models.CharField(max_length=24)
    note = models.CharField(max_length=2000)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['result', 'request_id'], name='review_request_unique'),
                       models.UniqueConstraint(fields=['result', 'revision'], name='review_revision_unique')]


class ReviewReceipt(models.Model):
    """Exact submitted-command proof for new reviews; never backfill legacy rows.

    TeacherReview retains the normalized idempotency fingerprint and immutable
    human record. This separate row preserves the pre-normalization digest and
    is written in the same transaction. Historical rows remain unverifiable.
    """
    review = models.OneToOneField(TeacherReview, primary_key=True, on_delete=models.PROTECT,
                                  related_name='exact_receipt')
    command_digest = models.CharField(max_length=64)
    created_at = models.DateTimeField(auto_now_add=True)


class AdapterRun(models.Model):
    """Immutable local adapter invocation and its exact selected observation set."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT, related_name='adapter_runs')
    actor = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    request_id = models.UUIDField()
    fingerprint = models.CharField(max_length=64)
    mode = models.CharField(max_length=24)
    scenario = models.CharField(max_length=24)
    selected_inputs = models.JSONField()
    result = models.OneToOneField(RiskResult, on_delete=models.PROTECT, related_name='adapter_run')
    selected_at = models.DateTimeField()
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['event', 'request_id'], name='adapter_event_request_unique')]
