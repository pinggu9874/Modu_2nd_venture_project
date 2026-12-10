from importlib import import_module
from django.apps import apps
from django.core.management.base import BaseCommand,CommandError
from django.db import transaction,connection
from fieldops.models import StorageUsage

class Command(BaseCommand):
    help='Read-only reconciliation of logical byte and packet counters.'
    @transaction.atomic
    def handle(self,**options):
        if connection.vendor=='postgresql':
            with connection.cursor() as cursor:cursor.execute('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ')
        expected=import_module('fieldops.migrations.0002_storageusage').expected(apps)
        from fieldops.models import OfflineRecord
        from django.db.models import Sum,Count
        for row in OfflineRecord.objects.values('event_id','source_id','channel').annotate(n=Count('id'),size_sum=Sum('size')).order_by():
            kind='media' if row['channel']=='video' else 'field'
            for scope in ('global','event:'+str(row['event_id']),'source:'+str(row['source_id'])):
                values=expected.setdefault(scope,dict(field_bytes=0,media_bytes=0,field_packets=0,media_packets=0))
                values[kind+'_bytes']+=row['size_sum'];values[kind+'_packets']+=row['n']
        from fieldwork.models import StudentSample
        for row in StudentSample.objects.values('share__event_id', 'share_id').annotate(n=Count('id'), size_sum=Sum('size')).order_by():
            for scope in ('global', 'event:'+str(row['share__event_id']), 'source:'+str(row['share_id'])):
                values = expected.setdefault(scope, dict(field_bytes=0, media_bytes=0, field_packets=0, media_packets=0))
                values['field_bytes'] += row['size_sum']
                values['field_packets'] += row['n']
        actual={d.pop('scope'):d for d in StorageUsage.objects.values()}
        if expected!={k:v for k,v in actual.items() if any(v.values())}:raise CommandError('Storage counter mismatch; preserve and investigate.')
        self.stdout.write('Storage totals match.')
