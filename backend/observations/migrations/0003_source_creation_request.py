from django.db import migrations, models


class Migration(migrations.Migration):
    dependencies = [('observations', '0002_device_credentials')]
    operations = [
        migrations.AddField(model_name='source', name='creation_request_id', field=models.UUIDField(editable=False, null=True)),
        migrations.AddConstraint(model_name='source', constraint=models.UniqueConstraint(fields=('event', 'creation_request_id'), name='source_event_creation_unique')),
    ]
