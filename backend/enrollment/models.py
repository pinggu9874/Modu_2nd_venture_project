import uuid
from django.conf import settings
from django.db import models


class Invitation(models.Model):
    id=models.UUIDField(primary_key=True,default=uuid.uuid4,editable=False)
    event=models.ForeignKey('observations.Event',on_delete=models.PROTECT)
    target=models.ForeignKey(settings.AUTH_USER_MODEL,on_delete=models.PROTECT,related_name='+')
    display_name=models.CharField(max_length=80)
    issuer=models.ForeignKey(settings.AUTH_USER_MODEL,on_delete=models.PROTECT,related_name='+')
    token_hash=models.CharField(max_length=64)
    status=models.CharField(max_length=12,default='issued')
    revision=models.PositiveIntegerField(default=1)
    expires_at=models.DateTimeField()
    created_at=models.DateTimeField(auto_now_add=True)
    claimed_at=models.DateTimeField(null=True)
    approved_at=models.DateTimeField(null=True)
    decided_at=models.DateTimeField(null=True)
    decided_by=models.ForeignKey(settings.AUTH_USER_MODEL,on_delete=models.PROTECT,null=True,related_name='+')
    reason=models.CharField(max_length=300,blank=True)
    class Meta:
        constraints=[models.UniqueConstraint(fields=['event','target'],condition=models.Q(status__in=['issued','pending','approved']),name='join_one_live_target'),
                     models.CheckConstraint(condition=models.Q(status__in=['issued','pending','approved','rejected','revoked']),name='join_status_valid')]


class EnrollmentReceipt(models.Model):
    actor=models.ForeignKey(settings.AUTH_USER_MODEL,on_delete=models.PROTECT)
    request_id=models.UUIDField()
    invitation=models.ForeignKey(Invitation,on_delete=models.PROTECT)
    digest=models.CharField(max_length=64)
    command=models.JSONField()
    result=models.JSONField()
    created_at=models.DateTimeField(auto_now_add=True)
    class Meta:
        constraints=[models.UniqueConstraint(fields=['actor','request_id'],name='join_request_unique')]
