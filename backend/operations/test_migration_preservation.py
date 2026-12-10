"""PostgreSQL additive migration proof with historical observations and closed snapshots."""
import hashlib
import uuid
from django.db import connection
from django.db.migrations.executor import MigrationExecutor
from django.test import TransactionTestCase
from django.utils import timezone

class OperationsMigrationPreservationTests(TransactionTestCase):
    def test_new_tables_do_not_relabel_or_rewrite_any_legacy_row(self):
        executor=MigrationExecutor(connection)
        leaves=executor.loader.graph.leaf_nodes()
        legacy=[x for x in leaves if x[0]!='operations']
        def snapshot(tables):
            result={}
            with connection.cursor() as cursor:
                for table in tables:
                    cursor.execute('SELECT to_jsonb(t)::text FROM '+connection.ops.quote_name(table)+' t ORDER BY 1')
                    rows=[r[0] for r in cursor.fetchall()]
                    result[table]=(len(rows),hashlib.sha256('\n'.join(rows).encode()).hexdigest())
            return result
        try:
            executor.migrate([('operations',None)])
            apps=executor.loader.project_state(legacy).apps
            U=apps.get_model('auth','User');teacher=U.objects.create(username='v041-migration-teacher');student=U.objects.create(username='v041-migration-student')
            Event=apps.get_model('observations','Event');event=Event.objects.create(owner=teacher,name='Historical closed synthetic event')
            Source=apps.get_model('observations','Source');source=Source.objects.create(event=event,device_label='Preserved old stream',kind='development',modality='video',subject_ref='opaque-unassigned-student-ref',enabled=False)
            Observation=apps.get_model('observations','Observation');Observation.objects.create(source=source,producer=teacher,request_id=uuid.uuid4(),fingerprint='a'*64,received_at=timezone.now(),status='missing',payload={'original':'keep exactly','한글':[1,False,None]})
            Reconcile=apps.get_model('observations','ReconciliationReceipt');Reconcile.objects.create(source=source,actor=teacher,request_id=uuid.uuid4(),request_digest='b'*64,result={'status':'unknown','immutable':True})
            Member=apps.get_model('gatherings','Membership');member=Member.objects.create(event=event,user=student,role='student',display_name='Preserved historical name',active=False,disposition='departed',attendance_review_required=True)
            Round=apps.get_model('gatherings','Round');rd=Round.objects.create(event=event,number=1,instruction='Original instruction',place='Original gate',status='completed',created_by=teacher,closed_at=timezone.now(),completion_snapshot={'original':['confirmed','student',1]})
            Target=apps.get_model('gatherings','Target');Target.objects.create(round=rd,member=member,display_name='Snapshot name',help_open=True,help_requested_at=timezone.now(),acknowledged_at=timezone.now(),confirmed_at=timezone.now(),confirmed_by=teacher)
            State=apps.get_model('gatherings','EventState');State.objects.create(event=event,revision=21,activity_started_at=timezone.now(),ended_at=timezone.now(),closure_snapshot={'immutable':'prior closure','round':str(rd.pk)})
            Receipt=apps.get_model('gatherings','Receipt');Receipt.objects.create(event=event,actor=teacher,request_id=uuid.uuid4(),digest='c'*64,command={'action':'end_event'},result={'original':True})
            tables=sorted(t for t in connection.introspection.table_names() if t!='django_migrations')
            before=snapshot(tables)
            MigrationExecutor(connection).migrate(leaves)
            self.assertEqual(snapshot(tables),before)
            current=MigrationExecutor(connection).loader.project_state(leaves).apps
            for model in ['ParticipantSourceLink','SafetyCase','SafetyAction','OperationReceipt']:
                self.assertEqual(current.get_model('operations',model).objects.count(),0)
        finally:
            MigrationExecutor(connection).migrate(leaves)
