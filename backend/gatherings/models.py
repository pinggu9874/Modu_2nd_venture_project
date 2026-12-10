import uuid
from django.conf import settings
from django.db import models


class Membership(models.Model):
    """Event role, provisioned manually or after enrollment approval; not device identity."""
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT)
    user = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    role = models.CharField(max_length=10, choices=[('student', 'student'), ('teacher', 'teacher')])
    display_name = models.CharField(max_length=80)
    active = models.BooleanField(default=True)
    join_invitation_id = models.UUIDField(null=True, editable=False)
    disposition = models.CharField(max_length=12, default='expected')
    # Identity approval does not attest current attendance. Old round snapshots
    # remain untouched until a teacher records a new, explicit attendance act.
    attendance_review_required = models.BooleanField(default=False)
    class Meta:
        constraints = [models.UniqueConstraint(fields=['event', 'user'], name='gather_member_unique'),
                       models.CheckConstraint(condition=models.Q(role__in=['student','teacher']), name='gather_member_role'),
                       models.CheckConstraint(condition=models.Q(disposition__in=['expected','late','absent','departed']), name='gather_member_disposition')]


class EventState(models.Model):
    event = models.OneToOneField('observations.Event', primary_key=True, on_delete=models.PROTECT)
    revision = models.PositiveIntegerField(default=0)
    activity_started_at = models.DateTimeField(null=True)
    ended_at = models.DateTimeField(null=True)
    closure_snapshot = models.JSONField(null=True, editable=False)


class Round(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT)
    number = models.PositiveIntegerField()
    instruction = models.CharField(max_length=500)
    place = models.CharField(max_length=120)
    status = models.CharField(max_length=12, default='open')
    created_by = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT, related_name='+')
    created_at = models.DateTimeField(auto_now_add=True)
    closed_at = models.DateTimeField(null=True)
    completion_snapshot = models.JSONField(null=True, editable=False)
    review_required = models.BooleanField(default=False)
    class Meta:
        constraints = [models.UniqueConstraint(fields=['event','number'], name='gather_round_number'),
                       models.UniqueConstraint(fields=['event'], condition=models.Q(status='open'), name='gather_one_open'),
                       models.CheckConstraint(condition=models.Q(status__in=['open','completed','cancelled']), name='gather_round_status')]


class Target(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    round = models.ForeignKey(Round, on_delete=models.PROTECT, related_name='targets')
    member = models.ForeignKey(Membership, on_delete=models.PROTECT)
    display_name = models.CharField(max_length=80)
    acknowledged_at = models.DateTimeField(null=True)
    help_open = models.BooleanField(default=False)
    help_requested_at = models.DateTimeField(null=True)
    confirmed_at = models.DateTimeField(null=True)
    confirmed_by = models.ForeignKey(settings.AUTH_USER_MODEL, null=True, on_delete=models.PROTECT, related_name='+')
    disposition = models.CharField(max_length=12, default='expected')
    class Meta:
        constraints = [models.UniqueConstraint(fields=['round','member'], name='gather_target_unique'),
                       models.CheckConstraint(condition=models.Q(disposition__in=['expected','late','absent','departed','removed']),name='gather_target_disposition')]


class RosterChange(models.Model):
    """Append-only attendance corrections; reversal is another row, not deletion."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    event = models.ForeignKey('observations.Event',on_delete=models.PROTECT)
    round = models.ForeignKey(Round,on_delete=models.PROTECT)
    target = models.ForeignKey(Target,on_delete=models.PROTECT)
    member = models.ForeignKey(Membership,on_delete=models.PROTECT)
    actor = models.ForeignKey(settings.AUTH_USER_MODEL,on_delete=models.PROTECT)
    kind = models.CharField(max_length=24)
    reason = models.CharField(max_length=300)
    before = models.JSONField()
    after = models.JSONField()
    reverses = models.OneToOneField('self',null=True,on_delete=models.PROTECT,related_name='reversal')
    created_at = models.DateTimeField(auto_now_add=True)


class Receipt(models.Model):
    """Committed commands are the append-only application audit trail and retry receipts."""
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT)
    actor = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    request_id = models.UUIDField()
    digest = models.CharField(max_length=64)
    command = models.JSONField()
    result = models.JSONField()
    created_at = models.DateTimeField(auto_now_add=True)
    class Meta:
        constraints = [models.UniqueConstraint(fields=['event','actor','request_id'], name='gather_receipt_unique')]
