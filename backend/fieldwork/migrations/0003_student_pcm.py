from django.db import migrations, models

def protect_pcm(apps,schema_editor):
    from django.db.migrations.exceptions import IrreversibleError
    samples=apps.get_model('fieldwork','StudentSample').objects.using(schema_editor.connection.alias)
    if samples.filter(pcm_bytes__isnull=False).exists():
        raise IrreversibleError('Original student PCM exists. Keep this schema and restore a separately verified backup.')


class Migration(migrations.Migration):
    dependencies = [('fieldwork','0002_student_clock')]
    operations = [migrations.AddField(model_name='studentsample',name='pcm_bytes',
                                      field=models.BinaryField(null=True,editable=False)),
                  migrations.RunPython(migrations.RunPython.noop,protect_pcm)]
