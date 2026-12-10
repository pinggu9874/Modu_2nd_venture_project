import uuid
from django.db import migrations,models
import django.db.models.deletion as delete

class Migration(migrations.Migration):
    dependencies=[('fieldops','0002_storageusage')]
    operations=[migrations.CreateModel(name='OfflineRecord',fields=[
      ('id',models.UUIDField(primary_key=True,default=uuid.uuid4,serialize=False)),
      ('event',models.ForeignKey(to='observations.event',on_delete=delete.PROTECT)),
      ('source',models.ForeignKey(to='observations.source',on_delete=delete.PROTECT)),
      ('channel',models.CharField(max_length=16)),('session_id',models.UUIDField()),
      ('measured',models.DateTimeField()),('digest',models.CharField(max_length=64)),('size',models.PositiveIntegerField()),
      ('disposition',models.CharField(max_length=20)),('reason',models.CharField(max_length=48)),
      ('payload',models.JSONField()),('received',models.DateTimeField(auto_now_add=True))])]
