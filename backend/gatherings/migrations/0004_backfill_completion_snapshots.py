from django.db import migrations


def backfill(apps, schema_editor):
    Round = apps.get_model('gatherings', 'Round')
    Target = apps.get_model('gatherings', 'Target')
    def iso(value):
        return value.isoformat() if value else None
    for r in Round.objects.using(schema_editor.connection.alias).filter(status='completed', completion_snapshot__isnull=True).iterator():
        rows = [{'id':str(t.pk), 'display_name':t.display_name, 'disposition':t.disposition,
                 'acknowledged_at':iso(t.acknowledged_at), 'confirmed_at':iso(t.confirmed_at),
                 'confirmed_by':t.confirmed_by_id, 'help_open':t.help_open,
                 'help_requested_at':iso(t.help_requested_at)}
                for t in Target.objects.using(schema_editor.connection.alias).filter(round_id=r.pk).order_by('id')]
        # Legacy records can have help resolved after completion. Do not pretend this
        # is an original point-in-time snapshot; explicitly label migration origin.
        r.completion_snapshot = {'origin':'legacy_records_at_migration', 'captured_at':None,
            'closed_at':iso(r.closed_at), 'targets':rows,
            'counts':{'total':len(rows),'required':len(rows),'confirmed':sum(bool(t['confirmed_at']) for t in rows),
                      'late':0,'absent':0,'departed':0,'removed':0,'unresolved_help':sum(t['help_open'] for t in rows)}}
        r.save(using=schema_editor.connection.alias, update_fields=['completion_snapshot'])


class Migration(migrations.Migration):
    dependencies = [('gatherings','0003_rosterchange_membership_disposition_and_more')]
    operations = [migrations.RunPython(backfill, migrations.RunPython.noop)]
