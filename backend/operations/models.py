import uuid
from django.conf import settings
from django.db import models
from django.utils import timezone


class ParticipantSourceLink(models.Model):
    """A source's original student attribution never changes or disappears."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    source = models.OneToOneField('observations.Source', on_delete=models.PROTECT, related_name='participant_link')
    member = models.ForeignKey('gatherings.Membership', on_delete=models.PROTECT)
    created_by = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT, related_name='+')
    created_at = models.DateTimeField(default=timezone.now, editable=False)
    verified_at = models.DateTimeField()
    reason = models.CharField(max_length=300)
    revision = models.PositiveIntegerField(default=1)
    ended_at = models.DateTimeField(null=True)
    ended_by = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT, related_name='+', null=True)
    end_reason = models.CharField(max_length=300, blank=True)

    class Meta:
        constraints = [models.CheckConstraint(condition=models.Q(revision__gte=1), name='operation_link_revision'),
            models.CheckConstraint(condition=(models.Q(ended_at__isnull=True, ended_by__isnull=True) | models.Q(ended_at__isnull=False, ended_by__isnull=False)), name='operation_link_ended_pair')]
        indexes = [models.Index(fields=['member', 'ended_at'], name='operation_link_member')]


class SafetyCase(models.Model):
    """Human requests and responses; independent of AI and frozen roll calls."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT, related_name='safety_cases')
    member = models.ForeignKey('gatherings.Membership', on_delete=models.PROTECT)
    sequence = models.PositiveBigIntegerField()
    origin = models.CharField(max_length=16)
    opened_by = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT, related_name='+')
    received_at = models.DateTimeField(default=timezone.now, editable=False)
    opened_while_removed = models.BooleanField(default=False)
    roster_removed_at = models.DateTimeField(null=True)
    stage_at_open = models.CharField(max_length=16)
    originating_round = models.ForeignKey('gatherings.Round', on_delete=models.PROTECT, null=True)
    state = models.CharField(max_length=24, default='open')
    revision = models.PositiveIntegerField(default=1)
    message = models.CharField(max_length=500, blank=True)
    display_reported_at = models.DateTimeField(null=True)
    student_response_at = models.DateTimeField(null=True)
    student_response = models.CharField(max_length=12, blank=True)
    response_after_event_end = models.BooleanField(default=False)
    response_after_case_resolution = models.BooleanField(default=False)
    teacher_ack_at = models.DateTimeField(null=True)
    teacher_ack_by = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT, related_name='+', null=True)
    latest_action_at = models.DateTimeField(null=True)
    physical_confirmed_at = models.DateTimeField(null=True)
    physical_confirmed_by = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT, related_name='+', null=True)
    resolved_at = models.DateTimeField(null=True)
    resolved_by = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT, related_name='+', null=True)
    resolution_code = models.CharField(max_length=32, blank=True)
    resolution_note = models.CharField(max_length=1000, blank=True)

    class Meta:
        constraints = [
            models.UniqueConstraint(fields=['event', 'sequence'], name='operation_case_sequence'),
            models.CheckConstraint(condition=models.Q(revision__gte=1, sequence__gte=1), name='operation_case_revision'),
            models.CheckConstraint(condition=models.Q(origin__in=['student_sos','teacher_call']), name='operation_case_origin'),
            models.CheckConstraint(condition=models.Q(stage_at_open__in=['preparation','activity','closed_late']), name='operation_case_stage'),
            models.CheckConstraint(condition=models.Q(state__in=['open','acknowledged','acting','physically_confirmed','resolved']), name='operation_case_state'),
            models.CheckConstraint(condition=models.Q(student_response__in=['','seen','coming']), name='operation_case_response'),
            models.CheckConstraint(condition=(models.Q(state='resolved', resolved_at__isnull=False, resolved_by__isnull=False, resolution_code='directly_checked', physical_confirmed_at__isnull=False) | (~models.Q(state='resolved') & models.Q(resolved_at__isnull=True, resolved_by__isnull=True, resolution_code=''))), name='operation_case_resolution'),
            models.CheckConstraint(condition=(models.Q(physical_confirmed_at__isnull=True, physical_confirmed_by__isnull=True) | models.Q(physical_confirmed_at__isnull=False, physical_confirmed_by__isnull=False)), name='operation_physical_pair'),
        ]
        indexes = [models.Index(fields=['event','state','-sequence'], name='operation_case_open'), models.Index(fields=['member','-sequence'], name='operation_case_member')]


class SafetyAction(models.Model):
    case = models.ForeignKey(SafetyCase, on_delete=models.PROTECT, related_name='actions')
    actor = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    action = models.CharField(max_length=32)
    case_revision = models.PositiveIntegerField()
    created_at = models.DateTimeField(default=timezone.now, editable=False)
    note = models.CharField(max_length=1000, blank=True)
    response = models.CharField(max_length=12, blank=True)
    action_code = models.CharField(max_length=24, blank=True)
    after_event_end = models.BooleanField(default=False)
    after_case_resolution = models.BooleanField(default=False)
    before = models.JSONField()
    after = models.JSONField()

    class Meta:
        constraints = [models.UniqueConstraint(fields=['case','case_revision'], name='operation_action_revision')]
        indexes = [models.Index(fields=['actor','created_at'], name='operation_action_actor')]


class SosAudit(models.Model):
    event_id = models.UUIDField()
    actor = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    key = models.UUIDField()
    kind = models.CharField(max_length=24)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['event_id','actor','key','kind'],name='sos_audit_once')]


class OperationReceipt(models.Model):
    """Append-only exact command receipt; no credential or AI authority."""
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT)
    actor = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    request_id = models.UUIDField()
    request_digest = models.CharField(max_length=64)
    command = models.JSONField()
    case = models.ForeignKey(SafetyCase, on_delete=models.PROTECT, null=True)
    link = models.ForeignKey(ParticipantSourceLink, on_delete=models.PROTECT, null=True)
    result = models.JSONField()
    committed_at = models.DateTimeField(default=timezone.now, editable=False)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['actor','request_id'], name='operation_actor_request')]
        indexes = [models.Index(fields=['event','committed_at','id'], name='operation_receipt_event')]
