from copy import deepcopy
from django.db import transaction
from django.db.models import Q
from django.shortcuts import get_object_or_404
from rest_framework.response import Response
from observations.models import Event
from observations.views import InputView
from .models import Receipt
from .services import snapshot, command, validate, role_for
from .confirmation import confirmation


class Events(InputView):
    def get(self, request):
        rows = list(Event.objects.filter(Q(owner=request.user)|Q(membership__user=request.user,membership__active=True)).distinct().order_by('-created_at')[:101])
        return Response({'results':[{'id':str(e.pk),'name':e.name,'role':role_for(e,request.user)} for e in rows[:100]],'truncated':len(rows)>100})


class State(InputView):
    def get(self, request, event_id):
        # One read transaction avoids mixing revisions from different commits.
        with transaction.atomic():
            event = get_object_or_404(Event,pk=event_id)
            # PG repeatable read isn't assumed: lock event for a coherent view.
            event = Event.objects.select_for_update().get(pk=event.pk)
            data = snapshot(event,request.user)
        return Response(data)


class Actions(InputView):
    def post(self, request, event_id):
        raw = deepcopy(request.data)
        data = validate(deepcopy(raw))
        result = command(event_id,request.user,data)
        return Response({**result, 'confirmation': confirmation(request.user, event_id, 'gather', raw)})


class Audit(InputView):
    def get(self, request, event_id):
        event = get_object_or_404(Event,pk=event_id)
        if role_for(event,request.user) != 'teacher':
            from rest_framework.exceptions import NotFound
            raise NotFound()
        rows = list(Receipt.objects.filter(event=event).order_by('-id')[:101])
        return Response({'results':[{'actor':r.actor_id,'command':r.command,'result':r.result,'recorded_at':r.created_at.isoformat()} for r in rows[:100]],'truncated':len(rows)>100})

class RosterActions(InputView):
    def post(self,request,event_id):
        from . import roster
        raw=deepcopy(request.data)
        data=roster.validate(deepcopy(raw))
        result=roster.command(event_id,request.user,data)
        return Response({**result, 'confirmation': confirmation(request.user, event_id, 'roster', raw)})
