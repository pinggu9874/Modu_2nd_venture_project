"""Teacher-only forward cursor. This feed never changes or acknowledges a case."""
from django.shortcuts import get_object_or_404
from rest_framework.exceptions import NotFound, ValidationError
from rest_framework.response import Response
from observations.models import Event
from gatherings.services import role_for
from .views import OperationsView
from . import services as s


class SosFeed(OperationsView):
    def get(self, request, event_id):
        event = get_object_or_404(Event, pk=event_id)
        if role_for(event, request.user) != 'teacher':
            raise NotFound()
        params = request.query_params
        value = params.get('after', '0')
        if (set(params) - {'after'} or len(params.getlist('after')) > 1
                or not value.isascii() or not value.isdigit() or len(value) > 19
                or not 0 <= int(value) <= 9223372036854775807):
            raise ValidationError({'code': 'invalid_cursor'})
        rows = list(s.visible_cases(event, request.user, 'teacher')
                    .filter(origin='student_sos', sequence__gt=int(value))
                    .order_by('sequence')[:101])
        page = rows[:100]
        # String cursor prevents loss of precision at the JavaScript boundary.
        response = Response({'event_id': str(event.pk), 'role': 'teacher',
            'results': [{**s.case_json(c), 'sequence_cursor': str(c.sequence)} for c in page],
            'has_more': len(rows) > 100,
            'next_cursor': str(page[-1].sequence) if page else str(int(value))})
        response['Cache-Control'] = 'private, no-store'
        return response
