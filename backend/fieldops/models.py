import uuid
from django.conf import settings
from django.db import models
from django.utils import timezone


class FieldState(models.Model):
    event = models.OneToOneField('observations.Event', on_delete=models.PROTECT, primary_key=True)
    revision = models.PositiveIntegerField(default=0)
    mode = models.CharField(max_length=16, default='preparation')
    plan = models.JSONField(default=dict)


class CaptureSession(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT)
    teacher = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    label = models.CharField(max_length=80)
    started_at = models.DateTimeField(default=timezone.now)
    ended_at = models.DateTimeField(null=True)


class ChannelBinding(models.Model):
    source = models.OneToOneField('observations.Source', on_delete=models.PROTECT, primary_key=True)
    session = models.ForeignKey(CaptureSession, on_delete=models.PROTECT, related_name='channels')


class FieldPacket(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    binding = models.ForeignKey(ChannelBinding, on_delete=models.PROTECT)
    credential = models.ForeignKey('observations.DeviceCredential', on_delete=models.PROTECT)
    request_id = models.UUIDField()
    sequence = models.PositiveBigIntegerField()
    boot_id = models.UUIDField()
    monotonic_ms = models.PositiveBigIntegerField()
    observed_at = models.DateTimeField()
    received_at = models.DateTimeField(default=timezone.now)
    kind = models.CharField(max_length=16)
    payload = models.JSONField()
    digest = models.CharField(max_length=64)
    size = models.PositiveIntegerField()
    clock_skew = models.BooleanField(default=False)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['binding','request_id'],name='field_packet_request'),
                       models.UniqueConstraint(fields=['binding','boot_id','sequence'],name='field_packet_sequence')]
        indexes = [models.Index(fields=['binding','-observed_at'],name='field_packet_time')]


class FieldAction(models.Model):
    event = models.ForeignKey('observations.Event', on_delete=models.PROTECT)
    actor = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.PROTECT)
    request_id = models.UUIDField()
    digest = models.CharField(max_length=64)
    command = models.JSONField()
    result = models.JSONField()
    created_at = models.DateTimeField(default=timezone.now)

    class Meta:
        constraints = [models.UniqueConstraint(fields=['actor','request_id'],name='field_actor_request')]
        indexes = [models.Index(fields=['event','-id'],name='field_action_event')]


class StorageUsage(models.Model):
    scope=models.CharField(primary_key=True,max_length=64)
    field_bytes=models.PositiveBigIntegerField(default=0)
    media_bytes=models.PositiveBigIntegerField(default=0)
    field_packets=models.PositiveBigIntegerField(default=0)
    media_packets=models.PositiveBigIntegerField(default=0)
    @property
    def total(self):return self.field_bytes+self.media_bytes

class OfflineRecord(models.Model):
    id=models.UUIDField(primary_key=True,default=uuid.uuid4)
    event=models.ForeignKey('observations.Event',on_delete=models.PROTECT)
    source=models.ForeignKey('observations.Source',on_delete=models.PROTECT)
    channel=models.CharField(max_length=16)
    session_id=models.UUIDField()
    measured=models.DateTimeField()
    digest=models.CharField(max_length=64)
    size=models.PositiveIntegerField()
    disposition=models.CharField(max_length=20)
    reason=models.CharField(max_length=48)
    payload=models.JSONField()
    received=models.DateTimeField(auto_now_add=True)

class OfflineCutoff(models.Model):
    scope=models.CharField(max_length=96,db_index=True)
    at=models.DateTimeField(default=timezone.now)
