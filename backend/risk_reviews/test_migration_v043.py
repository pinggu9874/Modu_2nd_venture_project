import json
import uuid
from django.db import connection
from django.db.migrations.executor import MigrationExecutor
from django.test import TransactionTestCase


class ReviewMigrationPreservationTests(TransactionTestCase):
    def test_add_receipt_table_preserves_existing_records_without_backfill(self):
        executor=MigrationExecutor(connection);leaves=executor.loader.graph.leaf_nodes()
        try:
            executor.migrate([('risk_reviews','0002_adapterrun')])
            apps=executor.loader.project_state([('risk_reviews','0002_adapterrun')]).apps
            User=apps.get_model('auth','User');Event=apps.get_model('observations','Event')
            Result=apps.get_model('risk_reviews','RiskResult');Review=apps.get_model('risk_reviews','TeacherReview')
            user=User.objects.create(username='v043-migration-legacy')
            event=Event.objects.create(owner_id=user.pk,name='Original synthetic event')
            result=Result.objects.create(event_id=event.pk,request_id=uuid.uuid4(),fingerprint='legacy result',
                state='candidate',adapter_version='fixture-v1',title='Old result',explanation='Old evidence',uncertainties=['fixture_only'])
            Review.objects.create(result_id=result.pk,actor_id=user.pk,request_id=uuid.uuid4(),fingerprint='legacy fingerprint',
                revision=1,state='reviewing',note='기존 합성 메모 원문')
            before={name:json.dumps(list(model.objects.order_by('pk').values()),sort_keys=True,default=str)
                    for name,model in [('user',User),('event',Event),('result',Result),('review',Review)]}
            MigrationExecutor(connection).migrate(leaves)
            current=MigrationExecutor(connection).loader.project_state(leaves).apps
            for name,app,model in [('user','auth','User'),('event','observations','Event'),
                                   ('result','risk_reviews','RiskResult'),('review','risk_reviews','TeacherReview')]:
                self.assertEqual(before[name],json.dumps(list(current.get_model(app,model).objects.order_by('pk').values()),sort_keys=True,default=str))
            self.assertEqual(current.get_model('risk_reviews','ReviewReceipt').objects.count(),0)
        finally:MigrationExecutor(connection).migrate(leaves)
