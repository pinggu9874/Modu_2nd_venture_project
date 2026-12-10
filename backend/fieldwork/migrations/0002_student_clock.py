from django.db import migrations, models

SQL = '''
CREATE FUNCTION fieldwork_student_cutoff() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF OLD.active AND OLD.role = 'student' AND (NOT NEW.active OR NEW.role <> 'student'
     OR OLD.user_id <> NEW.user_id OR OLD.event_id <> NEW.event_id) THEN
    INSERT INTO fieldops_offlinecutoff(scope,at) VALUES ('student:' || OLD.id::text,clock_timestamp());
  END IF;
  RETURN NULL;
END $$;
CREATE TRIGGER fieldwork_cut_student AFTER UPDATE ON gatherings_membership
FOR EACH ROW EXECUTE FUNCTION fieldwork_student_cutoff();
'''

def protect_clocks(apps,schema_editor):
    from django.db.migrations.exceptions import IrreversibleError
    db=schema_editor.connection.alias
    samples=apps.get_model('fieldwork','StudentSample').objects.using(db)
    cutoffs=apps.get_model('fieldops','OfflineCutoff').objects.using(db)
    if samples.filter(device_observed_at__isnull=False).exists() or cutoffs.filter(scope__startswith='student:').exists():
        raise IrreversibleError('Student timing or revocation evidence exists. Preserve the current schema.')


class Migration(migrations.Migration):
    dependencies = [('fieldwork','0001_initial')]
    operations = [
        migrations.AddField(model_name='studentsample',name='device_observed_at',field=models.DateTimeField(null=True)),
        migrations.AddField(model_name='studentsample',name='clock_uncertainty_ms',field=models.PositiveIntegerField(null=True)),
        migrations.RunSQL(SQL,reverse_sql='DROP TRIGGER fieldwork_cut_student ON gatherings_membership; DROP FUNCTION fieldwork_student_cutoff();'),
        migrations.RunPython(migrations.RunPython.noop,protect_clocks),
    ]
