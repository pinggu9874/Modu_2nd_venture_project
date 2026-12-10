from django.conf import settings
from django.db import migrations, models
import django.db.models.deletion

class Migration(migrations.Migration):
    dependencies = [('observations','0003_source_creation_request'),migrations.swappable_dependency(settings.AUTH_USER_MODEL)]
    operations = [migrations.CreateModel(name='ReconciliationReceipt',fields=[
        ('id',models.BigAutoField(auto_created=True,primary_key=True,serialize=False,verbose_name='ID')),
        ('request_id',models.UUIDField()),('request_digest',models.CharField(max_length=64)),
        ('result',models.JSONField()),('created_at',models.DateTimeField(auto_now_add=True)),
        ('actor',models.ForeignKey(on_delete=django.db.models.deletion.PROTECT,to=settings.AUTH_USER_MODEL)),
        ('source',models.ForeignKey(on_delete=django.db.models.deletion.PROTECT,to='observations.source'))],
        options={'constraints':[models.UniqueConstraint(fields=('source','actor','request_id'),name='reconcile_source_actor_request')]})]
