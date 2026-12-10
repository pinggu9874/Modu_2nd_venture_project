from django.db import migrations, models
from django.db.models import Sum,Count

def expected(apps):
    result={}
    for table,event,source,kind in [('FieldPacket','binding__session__event_id','binding_id','field'),('MediaChunk','source__event_id','source_id','media')]:
        model=apps.get_model('fieldops' if kind=='field' else 'observations',table)
        for row in model.objects.values(event,source).annotate(size_sum=Sum('size'),n=Count('pk')).order_by().iterator():
            for scope in ('global','event:'+str(row[event]),'source:'+str(row[source])):
                data=result.setdefault(scope,{'field_bytes':0,'media_bytes':0,'field_packets':0,'media_packets':0})
                data[kind+'_bytes']+=row['size_sum'];data[kind+'_packets']+=row['n']
    return result

def seed(apps,schema_editor):
    # Deploy with old writers stopped. Lock both append-only tables for a consistent cutover snapshot.
    if schema_editor.connection.vendor=='postgresql':
        schema_editor.execute('LOCK TABLE fieldops_fieldpacket, observations_mediachunk IN SHARE MODE')
    table=apps.get_model('fieldops','StorageUsage')
    table.objects.bulk_create([table(scope=scope,**data) for scope,data in expected(apps).items()])

class Migration(migrations.Migration):
    dependencies=[('fieldops','0001_initial')]
    operations=[migrations.CreateModel(name='StorageUsage',fields=[
        ('scope',models.CharField(primary_key=True,serialize=False,max_length=64)),
        ('field_bytes',models.PositiveBigIntegerField(default=0)),('media_bytes',models.PositiveBigIntegerField(default=0)),
        ('field_packets',models.PositiveBigIntegerField(default=0)),('media_packets',models.PositiveBigIntegerField(default=0))]),
        migrations.RunPython(seed,migrations.RunPython.noop)]
