from copy import deepcopy
from django.db import IntegrityError,transaction
from django.db.models import Q,Case,When,Value,IntegerField
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.response import Response
from observations.models import Event
from observations.views import InputView
from gatherings.models import EventState
from gatherings.confirmation import confirmation
from .models import Invitation,EnrollmentReceipt
from . import services as s

class JoinView(InputView):
    def handle_exception(self,exc):
        if isinstance(exc,IntegrityError) and ('join_request_unique' in str(exc) or 'enrollment_enrollmentreceipt.actor_id, enrollment_enrollmentreceipt.request_id' in str(exc)):
            return Response({'code':'request_reused'},status=409)
        return super().handle_exception(exc)
class TeacherEvents(JoinView):
    def get(self,request):
        events=list(Event.objects.filter(Q(owner=request.user)|Q(membership__user=request.user,membership__active=True,membership__role='teacher')).distinct().order_by('-created_at')[:101])
        return Response({'results':[{'id':str(e.pk),'name':e.name} for e in events[:100]],'truncated':len(events)>100})
class Invites(JoinView):
    def get(self,request,event_id):
        with transaction.atomic():
            event=get_object_or_404(Event.objects.select_for_update(),pk=event_id);s.teacher(event,request.user)
            state=EventState.objects.filter(event=event).first()
            # Historical reissues must not bury a still-actionable pending student.
            priority=Case(When(status__in=['issued','pending'],then=Value(0)),When(status='approved',then=Value(1)),default=Value(2),output_field=IntegerField())
            rows=list(s.with_membership_active(Invitation.objects.filter(event=event)).select_related('event','target').annotate(priority=priority).order_by('priority','-created_at')[:101])
            data={'results':[s.public(i,True) for i in rows[:100]],'truncated':len(rows)>100,'event_ended_at':s.iso(state.ended_at) if state else None,'event_revision':state.revision if state else 0,'server_time':timezone.now().isoformat()}
        return Response(data)
    def post(self,request,event_id):
        raw=deepcopy(request.data)
        result=s.issue(event_id,request.user,s.validate(deepcopy(raw),'issue'))
        return Response({**result, 'confirmation': confirmation(request.user,event_id,'enrollment_issue',raw)})
class Preview(JoinView):
    def post(self,request):return Response(s.preview(request.user,request.data.get('token') if isinstance(request.data,dict) else None))

class Claim(JoinView):
    def post(self,request,event_id=None):return Response(s.claim(request.user,s.validate(request.data,'claim'),event_id))
class Decision(JoinView):
    def post(self,request,event_id,inv_id):
        raw=deepcopy(request.data)
        result=s.decide(event_id,inv_id,request.user,s.validate(deepcopy(raw),'decide'))
        return Response({**result, 'confirmation': confirmation(request.user,event_id,'enrollment_decide',raw,inv_id)})
class Mine(JoinView):
    def get(self,request):
        rows=list(s.with_membership_active(Invitation.objects.filter(target=request.user,claimed_at__isnull=False)).select_related('event','target').order_by('-created_at')[:101])
        return Response({'results':[s.public(i) for i in rows[:100]],'truncated':len(rows)>100,'server_time':timezone.now().isoformat()})
class Audit(JoinView):
    def get(self,request,event_id):
        event=get_object_or_404(Event,pk=event_id);s.teacher(event,request.user)
        rows=list(EnrollmentReceipt.objects.filter(invitation__event=event).order_by('-id')[:101])
        return Response({'results':[{'actor':x.actor_id,'command':x.command,'result':x.result} for x in rows[:100]],'truncated':len(rows)>100})
