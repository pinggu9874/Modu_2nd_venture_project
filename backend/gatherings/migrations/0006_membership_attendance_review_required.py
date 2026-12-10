from django.db import migrations, models


class Migration(migrations.Migration):
    dependencies = [('gatherings', '0005_eventstate_closure_snapshot_eventstate_ended_at')]
    operations = [migrations.AddField(
        model_name='membership', name='attendance_review_required',
        field=models.BooleanField(default=False),
    )]
