import uuid
from django.db import migrations, models
import django.db.models.deletion

class Migration(migrations.Migration):
    dependencies=[('observations','0005_devicecommandreceipt')]
    operations=[migrations.CreateModel(name='MediaChunk',fields=[
        ('id',models.UUIDField(primary_key=True,default=uuid.uuid4,editable=False,serialize=False)),
        ('stream_id',models.UUIDField()),('sequence',models.PositiveBigIntegerField()),
        ('digest',models.CharField(max_length=64)),('size',models.PositiveIntegerField()),
        ('frames',models.PositiveSmallIntegerField()),('terminal',models.BooleanField(default=False)),
        ('packet',models.BinaryField()),('received_at',models.DateTimeField(auto_now_add=True)),
        ('source',models.ForeignKey(on_delete=django.db.models.deletion.PROTECT,to='observations.source')),
        ('device_credential',models.ForeignKey(on_delete=django.db.models.deletion.PROTECT,to='observations.devicecredential')),
    ],options={'constraints':[
        models.UniqueConstraint(fields=('source','stream_id','sequence'),name='media_source_stream_sequence'),
        models.CheckConstraint(condition=models.Q(size__gte=31,size__lte=524288),name='media_packet_size'),
    ]})]
