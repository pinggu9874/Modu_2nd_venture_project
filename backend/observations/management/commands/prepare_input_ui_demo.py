"""Create a fresh fictional dashboard owner. Password is emitted once, never fixed."""
import json
import secrets
import uuid
from datetime import timedelta

from django.contrib.auth import get_user_model
from django.core.management.base import BaseCommand
from django.db import transaction
from django.utils import timezone
from observations.models import Event, Source
from observations.serializers import ObservationInput
from observations.services import ingest


class Command(BaseCommand):
    help = 'Create a separate fictional teacher and return local-only credentials as JSON.'

    @transaction.atomic
    def handle(self, *args, **options):
        username = 'input-view-' + uuid.uuid4().hex[:12]
        password = secrets.token_urlsafe(24)
        owner = get_user_model().objects.create_user(username=username, password=password)
        event = Event.objects.create(owner=owner, name='[가상 시연] 가을 숲 체험')
        empty = Event.objects.create(owner=owner, name='[가상 시연] 입력 등록 전 행사')
        now = timezone.now()
        fixtures = [
            ('교사폰 · 위치', 'location', 'fresh'),
            ('학생 기기 01 · 위치', 'location', 'stale'),
            ('학생 기기 02 · 위치', 'location', 'permission'),
            ('학생 기기 03 · 위치', 'location', 'unknown'),
            ('학생 기기 04 · 위치', 'location', 'missing'),
            ('학생 기기 05 · 위치', 'location', 'future'),
            ('교사폰 · 음성', 'audio', 'media'),
            ('글래스 · 영상', 'video', 'media'),
            ('학생 기기 06 · 위치', 'location', 'none'),
        ]
        source_ids = {}
        for label, modality, case in fixtures:
            source = Source.objects.create(event=event, device_label=label, kind='development', modality=modality)
            source_ids[case if case != 'media' else modality] = str(source.id)
            if case == 'none':
                continue
            value = {'schema_version': '1.0', 'request_id': str(uuid.uuid4()), 'observed_at': now.isoformat(),
                     'status': 'observed', 'payload': {'latitude': 0, 'longitude': 0, 'accuracy_m': 10}}
            if case == 'stale':
                value['observed_at'] = (now - timedelta(minutes=10)).isoformat()
            if case == 'unknown':
                value['observed_at'] = None
            if case == 'future':
                value['observed_at'] = (now + timedelta(minutes=10)).isoformat()
            if case == 'permission':
                value.update(status='error', error_code='permission_denied', payload=None)
            if case == 'missing':
                value.update(status='missing', payload=None)
            if modality != 'location':
                value['payload'] = {'artifact_id': str(uuid.uuid4()), 'duration_ms': 1000}
            serializer = ObservationInput(data=value, context={'source': source})
            serializer.is_valid(raise_exception=True)
            ingest(source.id, owner, serializer.validated_data)
        self.stdout.write(json.dumps({'username': username, 'password': password, 'event_id': str(event.id),
                                      'empty_event_id': str(empty.id), 'source_ids': source_ids, 'fixture_only': True}))
