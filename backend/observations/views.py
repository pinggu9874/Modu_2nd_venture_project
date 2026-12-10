from django.db import OperationalError, connection, transaction
from django.db.models import OuterRef, Subquery
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.exceptions import APIException, ParseError, PermissionDenied, ValidationError
from rest_framework.parsers import JSONParser
from rest_framework.response import Response
from rest_framework.views import APIView

from .models import Event, Source, Observation
from .serializers import EventInput, SourceInput, SourceStateInput, ObservationInput
from .services import assess, ingest, observation_json, source_json
from .json_input import decode_json, InvalidJSONInput, InvalidJSONText, MAX_JSON_BYTES


class BoundedJSONParser(JSONParser):
    def parse(self, stream, media_type=None, parser_context=None):
        try:
            return decode_json(stream.read(MAX_JSON_BYTES + 1), (parser_context or {}).get('encoding', 'utf-8'))
        except InvalidJSONText:
            raise ParseError({'code': 'invalid_text'})
        except InvalidJSONInput:
            raise ParseError('Invalid or ambiguous JSON input.')


class InputView(APIView):
    parser_classes = [BoundedJSONParser]

    def handle_exception(self, exc):
        if isinstance(exc, OperationalError):
            # SQLSTATE is stable across PostgreSQL message languages. These
            # failures abort the write; retry the original request, never a new ID.
            cause = exc.__cause__
            state = getattr(cause, 'sqlstate', None) or getattr(cause, 'pgcode', None)
            retryable = state in {'55P03', '40P01', '40001'}
            if connection.vendor == 'sqlite':
                retryable = any(word in str(exc).lower() for word in ('locked', 'busy'))
            if retryable:
                return Response({'code': 'database_busy'}, status=503,
                                headers={'Retry-After': '1'})
        return super().handle_exception(exc)

    def initial(self, request, *args, **kwargs):
        super().initial(request, *args, **kwargs)
        expected = request.headers.get('X-Workflow-Actor')
        if expected is not None:
            from .device_auth import DevicePrincipal
            # This header binds a browser workflow to its signed-in account.
            # A device principal is source-scoped and must never impersonate it.
            if isinstance(request.user, DevicePrincipal):
                raise PermissionDenied({'code': 'workflow_actor_not_supported'})
            if expected != str(request.user.pk):
                raise PermissionDenied({'code': 'actor_changed'})

    def finalize_response(self, request, response, *args, **kwargs):
        response = super().finalize_response(request, response, *args, **kwargs)
        response['Cache-Control'] = 'no-store'
        return response

    def event(self, event_id):
        return get_object_or_404(Event, id=event_id, owner=self.request.user)

    def source(self, event_id, source_id):
        return get_object_or_404(Source, id=source_id, event=self.event(event_id))


def event_json(event):
    return {'id': str(event.id), 'name': event.name, 'created_at': event.created_at.isoformat()}


class Events(InputView):
    def get(self, request):
        # This prototype exposes a bounded owner-scoped list, not a school roster.
        rows = list(Event.objects.filter(owner=request.user).order_by('-created_at', '-id')[:101])
        return Response({'results': [event_json(x) for x in rows[:100]], 'truncated': len(rows) > 100})

    def post(self, request):
        if not request.user.is_staff:
            raise PermissionDenied('Prototype event provisioning requires a staff account.')
        s = EventInput(data=request.data)
        s.is_valid(raise_exception=True)
        event = Event.objects.create(owner=request.user, **s.validated_data)
        return Response(event_json(event), status=201)


class SourceCreationConflict(APIException):
    status_code = 409
    default_detail = 'This source creation request was already used with different fields.'


class Sources(InputView):
    def get(self, request, event_id):
        return Response({'results': [source_json(x) for x in self.event(event_id).sources.order_by('created_at', 'id')]})

    def post(self, request, event_id):
        if isinstance(request.data, dict) and 'request_id' in request.data:
            from .device_commands import execute
            result, status = execute(event_id, request.user, 'create', request.data)
            return Response(result, status=status)
        event = self.event(event_id)
        s = SourceInput(data=request.data)
        s.is_valid(raise_exception=True)
        values = dict(s.validated_data)
        request_id = values.pop('request_id', None)
        # Bounded streams also bound the status snapshot work.
        with transaction.atomic():
            Event.objects.select_for_update().get(id=event.id)
            if request_id is not None:
                existing = event.sources.filter(creation_request_id=request_id).first()
                if existing:
                    if any(getattr(existing, key) != value for key, value in values.items()):
                        raise SourceCreationConflict()
                    return Response(source_json(existing), status=200)
            if event.sources.count() >= 100:
                raise ValidationError('This prototype permits up to 100 input streams per event.')
            source = Source.objects.create(event=event, creation_request_id=request_id, **values)
        return Response(source_json(source), status=201)


class SourceState(InputView):
    def patch(self, request, event_id, source_id):
        source = self.source(event_id, source_id)
        s = SourceStateInput(data=request.data)
        s.is_valid(raise_exception=True)
        with transaction.atomic():
            source = Source.objects.select_for_update().get(id=source.id)
            source.enabled = s.validated_data['enabled']
            source.save(update_fields=['enabled'])
        return Response(source_json(source))


class Observations(InputView):
    def post(self, request, event_id, source_id):
        source = self.source(event_id, source_id)
        s = ObservationInput(data=request.data, context={'source': source})
        s.is_valid(raise_exception=True)
        row, created = ingest(source.id, request.user, s.validated_data)
        source.refresh_from_db()
        result = observation_json(row, source, timezone.now())
        result['created'] = created
        return Response(result, status=201 if created else 200)

    def get(self, request, event_id, source_id):
        source = self.source(event_id, source_id)
        try:
            limit = int(request.query_params.get('limit', '50'))
            offset = int(request.query_params.get('offset', '0'))
            if not 1 <= limit <= 100 or not 0 <= offset <= 10000:
                raise ValueError()
        except ValueError:
            raise ValidationError('limit must be 1..100; offset must be 0..10000.')
        rows = list(source.observations.order_by('-received_at', '-id')[offset:offset + limit + 1])
        now = timezone.now()
        return Response({'results': [observation_json(x, source, now) for x in rows[:limit]],
                         'next_offset': offset + limit if len(rows) > limit and offset + limit <= 10000 else None,
                         'truncated': len(rows) > limit})


class ObservationDetail(InputView):
    def get(self, request, event_id, source_id, observation_id):
        source = self.source(event_id, source_id)
        row = get_object_or_404(Observation, id=observation_id, source=source)
        return Response(observation_json(row, source, timezone.now()))


class InputStatus(InputView):
    def get(self, request, event_id):
        event = self.event(event_id)
        now = timezone.now()
        streams = []
        latest = Observation.objects.filter(source_id=OuterRef('pk')).order_by('-received_at', '-id')
        sources = list(event.sources.annotate(latest_receipt_id=Subquery(latest.values('pk')[:1])).order_by('created_at', 'id'))
        # Fetch only the selected receipts, never all observation history or raw
        # payloads. The ordering matches the existing source/receipt index.
        receipts = Observation.objects.only('id', 'observed_at', 'received_at', 'status', 'error_code', 'clock_skew').in_bulk(
            [s.latest_receipt_id for s in sources if s.latest_receipt_id is not None])
        for source in sources:
            # Latest receipt, NOT newest device timestamp: delayed/failed reports
            # must conservatively replace the previous ready state.
            row = receipts.get(source.latest_receipt_id)
            streams.append({'source': source_json(source),
                            'latest_observation_id': str(row.id) if row else None,
                            'observed_at': row.observed_at.isoformat() if row and row.observed_at else None,
                            'received_at': row.received_at.isoformat() if row else None,
                            'observation_status': row.status if row else None,
                            'error_code': row.error_code if row else '',
                            'assessment': assess(row, source, now)})
        return Response({'event_id': str(event.id), 'evaluated_at': now.isoformat(), 'streams': streams,
                         'risk_state': 'unknown', 'risk_reason': 'model_not_connected',
                         'configuration_state': 'configured' if streams else 'no_sources_registered'})
