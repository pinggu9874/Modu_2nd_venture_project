from copy import deepcopy
from django.db import transaction
from django.shortcuts import get_object_or_404
from rest_framework.exceptions import PermissionDenied, ValidationError
from rest_framework.response import Response
from observations.views import InputView
from .models import RiskResult
from .services import add_review, result_json, review_outcome, recover_review, with_latest_review


class Results(InputView):
    def get(self, request, event_id):
        event = self.event(event_id)
        try:
            limit = int(request.query_params.get('limit', 20))
            offset = int(request.query_params.get('offset', 0))
            if not 1 <= limit <= 50 or not 0 <= offset <= 10000:
                raise ValueError()
        except ValueError:
            raise ValidationError('limit must be 1..50; offset must be 0..10000.')
        rows = list(with_latest_review(event.risk_results).order_by('-created_at', '-id')[offset:offset+limit+1])
        return Response({'results': [result_json(x) for x in rows[:limit]], 'truncated': len(rows)>limit,
            'next_offset': offset+limit if len(rows)>limit and offset+limit<=10000 else None,
            'model_connected': False, 'risk_state': 'unknown'})


class ResultDetail(InputView):
    def get(self, request, event_id, result_id):
        return Response(result_json(get_object_or_404(RiskResult, id=result_id, event=self.event(event_id)), detail=True))


class Reviews(InputView):
    @transaction.atomic
    def post(self, request, event_id, result_id):
        self.event(event_id)
        raw = deepcopy(request.data)
        row, created = add_review(event_id, result_id, request.user, raw)
        return Response(review_outcome(event_id, result_id, request.user, raw, row, created=created),
                        status=201 if created else 200)


class ReviewRecovery(InputView):
    def post(self, request, event_id, result_id):
        if not request.headers.get('X-Workflow-Actor'):
            raise PermissionDenied({'code': 'workflow_actor_required'})
        self.event(event_id)
        data = request.data
        if (not isinstance(data, dict) or set(data) != {'kind', 'command'} or
            data.get('kind') != 'risk_review' or not isinstance(data.get('command'), dict)):
            raise ValidationError({'code': 'invalid_review_recovery'})
        return Response(recover_review(event_id, result_id, request.user, deepcopy(data['command'])))
