from django.db import migrations,models
from django.utils import timezone

# Track a revocation even when an operator later re-enables the account, role or source.
SQL = """
CREATE FUNCTION fieldops_offline_cutoff() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE label text;
BEGIN
 CASE TG_TABLE_NAME
 WHEN 'observations_source' THEN
   IF OLD.enabled AND NOT NEW.enabled THEN label := 'source:' || OLD.id::text; END IF;
 WHEN 'auth_user' THEN
   IF OLD.is_active AND NOT NEW.is_active THEN label := 'user:' || OLD.id::text; END IF;
 WHEN 'observations_event' THEN
   IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN label := 'event:' || OLD.id::text; END IF;
 WHEN 'gatherings_membership' THEN
   IF OLD.active AND OLD.role='teacher' THEN
      IF TG_OP='DELETE' THEN label := 'member:' || OLD.event_id::text || ':' || OLD.user_id::text;
      ELSIF NOT NEW.active OR NEW.role!='teacher' OR OLD.user_id!=NEW.user_id OR OLD.event_id!=NEW.event_id THEN
          label := 'member:' || OLD.event_id::text || ':' || OLD.user_id::text;
      END IF;
   END IF;
 END CASE;
 IF label IS NOT NULL THEN
   INSERT INTO fieldops_offlinecutoff(scope,at) VALUES(label,clock_timestamp());
 END IF;
 RETURN NULL;
END $$;
CREATE TRIGGER fieldops_cutoff_source AFTER UPDATE OF enabled ON observations_source FOR EACH ROW EXECUTE FUNCTION fieldops_offline_cutoff();
CREATE TRIGGER fieldops_cutoff_user AFTER UPDATE OF is_active ON auth_user FOR EACH ROW EXECUTE FUNCTION fieldops_offline_cutoff();
CREATE TRIGGER fieldops_cutoff_owner AFTER UPDATE OF owner_id ON observations_event FOR EACH ROW EXECUTE FUNCTION fieldops_offline_cutoff();
CREATE TRIGGER fieldops_cutoff_member AFTER UPDATE OR DELETE ON gatherings_membership FOR EACH ROW EXECUTE FUNCTION fieldops_offline_cutoff();
"""
REVERSE="""
DROP TRIGGER fieldops_cutoff_member ON gatherings_membership;
DROP TRIGGER fieldops_cutoff_owner ON observations_event;
DROP TRIGGER fieldops_cutoff_user ON auth_user;
DROP TRIGGER fieldops_cutoff_source ON observations_source;
DROP FUNCTION fieldops_offline_cutoff();
"""
class Migration(migrations.Migration):
    dependencies=[('fieldops','0003_offline'),('gatherings','0006_membership_attendance_review_required')]
    operations=[migrations.CreateModel(name='OfflineCutoff',fields=[
       ('id',models.BigAutoField(auto_created=True,primary_key=True,serialize=False,verbose_name='ID')),
       ('scope',models.CharField(max_length=96,db_index=True)),('at',models.DateTimeField(default=timezone.now))]),
       migrations.RunSQL(SQL,reverse_sql=REVERSE)]
