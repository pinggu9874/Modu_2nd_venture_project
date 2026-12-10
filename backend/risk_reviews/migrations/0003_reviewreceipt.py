from django.db import migrations, models
import django.db.models.deletion


class Migration(migrations.Migration):
    dependencies = [('risk_reviews', '0002_adapterrun')]

    operations = [
        migrations.CreateModel(
            name='ReviewReceipt',
            fields=[
                ('review', models.OneToOneField(on_delete=django.db.models.deletion.PROTECT,
                    primary_key=True, related_name='exact_receipt', serialize=False,
                    to='risk_reviews.teacherreview')),
                ('command_digest', models.CharField(max_length=64)),
                ('created_at', models.DateTimeField(auto_now_add=True)),
            ],
        ),
    ]
