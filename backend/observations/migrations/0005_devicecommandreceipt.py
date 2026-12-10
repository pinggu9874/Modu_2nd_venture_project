from django.conf import settings
from django.db import migrations, models
import django.db.models.deletion


class Migration(migrations.Migration):
    dependencies = [('observations', '0004_reconciliationreceipt'), migrations.swappable_dependency(settings.AUTH_USER_MODEL)]
    operations = [migrations.CreateModel(
        name='DeviceCommandReceipt',
        fields=[
            ('id', models.BigAutoField(auto_created=True, primary_key=True, serialize=False, verbose_name='ID')),
            ('request_id', models.UUIDField()), ('kind', models.CharField(max_length=8)),
            ('source_id', models.UUIDField(null=True)), ('target_id', models.UUIDField(null=True)),
            ('command_digest', models.CharField(max_length=64)), ('created_at', models.DateTimeField(auto_now_add=True)),
            ('actor', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, to=settings.AUTH_USER_MODEL)),
            ('event', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, to='observations.event')),
            ('result_source', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, to='observations.source')),
            ('result_credential', models.ForeignKey(null=True, on_delete=django.db.models.deletion.PROTECT, to='observations.devicecredential')),
        ], options={'constraints': [models.UniqueConstraint(fields=('event', 'request_id'), name='device_command_event_request')]})]
