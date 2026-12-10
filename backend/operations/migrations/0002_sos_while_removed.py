from django.db import migrations, models


class Migration(migrations.Migration):
    dependencies = [('operations', '0001_initial')]
    operations = [
        migrations.AddField(model_name='safetycase', name='opened_while_removed',
                            field=models.BooleanField(default=False)),
    ]
