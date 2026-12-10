"""Small, explicitly fictional input fixtures; not AI training data."""
import json
import uuid
from datetime import timedelta

from django.contrib.auth import get_user_model
from django.core.management.base import BaseCommand, CommandError
from django.db import transaction
from django.utils import timezone

from observations.models import Event, Source
from observations.serializers import ObservationInput
from observations.services import assess, ingest

DEMO_EVENT = uuid.UUID('4f3d3779-b492-4269-8404-f62e9e1b577b')
DEMO_USER = 'input-contract-demo-local'
CASES = ['fresh_location', 'stale_location', 'unknown_time', 'permission_error', 'missing_input',
         'future_clock', 'audio_metadata', 'video_metadata', 'never_received']


class Command(BaseCommand):
    help = 'Read fictional input demo state; --write explicitly adds a fresh fixture batch.'

    def add_arguments(self, parser):
        parser.add_argument('--write', action='store_true')

    def handle(self, *args, **options):
        if options['write']:
            self.write_fixtures()
        event = Event.objects.filter(id=DEMO_EVENT, owner__username=DEMO_USER).first()
        if not event:
            raise CommandError('No demo exists. Run input_demo --write once in a local development database.')
        now = timezone.now()
        result = {'fixture_only': True, 'event_id': str(event.id), 'observation_count': 0, 'streams': []}
        for source in event.sources.order_by('device_label'):
            row = source.observations.order_by('-received_at', '-id').first()
            result['observation_count'] += source.observations.count()
            result['streams'].append({'case': source.device_label, 'source_id': str(source.id),
                                      'observation_id': str(row.id) if row else None,
                                      'received_at': row.received_at.isoformat() if row else None,
                                      'assessment': assess(row, source, now)})
        self.stdout.write(json.dumps(result, ensure_ascii=False, indent=2))

    @transaction.atomic
    def write_fixtures(self):
        owner, created = get_user_model().objects.get_or_create(username=DEMO_USER)
        if created:
            owner.set_unusable_password()
            owner.save(update_fields=['password'])
        elif owner.has_usable_password() or owner.is_staff or owner.is_superuser:
            raise CommandError('Demo account collides with a usable account; no changes made.')
        event, _ = Event.objects.get_or_create(id=DEMO_EVENT, defaults={'owner': owner, 'name': '[FICTIONAL] Input contract demo'})
        if event.owner_id != owner.id:
            raise CommandError('Demo event identity collision; no changes made.')
        now = timezone.now()
        for case in CASES:
            modality = 'audio' if case.startswith('audio') else 'video' if case.startswith('video') else 'location'
            source_id = uuid.uuid5(DEMO_EVENT, case)
            source, _ = Source.objects.get_or_create(id=source_id, defaults={
                'event': event, 'device_label': case, 'kind': 'development', 'modality': modality})
            if source.event_id != event.id or source.kind != 'development' or source.modality != modality:
                raise CommandError('Demo source identity collision; no changes made.')
            if case == 'never_received':
                continue
            value = {'schema_version': '1.0', 'request_id': str(uuid.uuid4()), 'observed_at': now.isoformat(),
                     'status': 'observed', 'payload': {'latitude': 0.0, 'longitude': 0.0, 'accuracy_m': 10.0}}
            if case == 'stale_location':
                value['observed_at'] = (now - timedelta(minutes=10)).isoformat()
            if case == 'unknown_time':
                value['observed_at'] = None
            if case == 'future_clock':
                value['observed_at'] = (now + timedelta(minutes=10)).isoformat()
            if case == 'permission_error':
                value.update(status='error', error_code='permission_denied', payload=None)
            if case == 'missing_input':
                value.update(status='missing', payload=None)
            if modality in ('audio', 'video'):
                value['payload'] = {'artifact_id': str(uuid.uuid4()), 'duration_ms': 1000}
            serializer = ObservationInput(data=value, context={'source': source})
            serializer.is_valid(raise_exception=True)
            ingest(source.id, owner, serializer.validated_data)
