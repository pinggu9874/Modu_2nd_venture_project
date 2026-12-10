from copy import deepcopy
from django.http import Http404
from django.contrib.auth import get_user_model
from django.db import IntegrityError, transaction
from django.db.models import Q, Case, When, Value, IntegerField, OuterRef, Subquery, Count
from django.shortcuts import get_object_or_404
from rest_framework.exceptions import ValidationError, NotFound
from rest_framework.response import Response
from observations.models import Event
from observations.views import InputView
from gatherings.models import EventState, Membership
from gatherings.services import iso, role_for
from gatherings.confirmation import confirmation
from .models import ParticipantSourceLink, SafetyCase
from . import services as s


class OperationsView(InputView):
    def handle_exception(self,exc):
        if isinstance(exc,IntegrityError) and ('operation_actor_request' in str(exc) or 'operations_operationreceipt.actor_id, operations_operationreceipt.request_id' in str(exc)):
            return Response({'code':'request_reused'},status=409)
        return super().handle_exception(exc)


class Events(OperationsView):
    def get(self,request):
        # Fresh authorization once per response; no cross-request role cache.
        if not get_user_model().objects.filter(pk=request.user.pk,is_active=True).exists():
            raise NotFound()
        membership = Membership.objects.filter(event_id=OuterRef('pk'), user=request.user, active=True)
        rows = list(Event.objects.annotate(viewer_role=Subquery(membership.values('role')[:1]))
                    .filter(Q(owner=request.user) | Q(viewer_role__isnull=False))
                    .select_related('eventstate').order_by('-created_at', '-id')[:101])
        roles = {e.pk: 'teacher' if e.owner_id == request.user.pk else e.viewer_role for e in rows[:100]}
        teachers=[eid for eid,role in roles.items() if role=='teacher']
        students=[eid for eid,role in roles.items() if role=='student']
        counts=dict(SafetyCase.objects.filter(Q(event_id__in=teachers)|Q(event_id__in=students,member__user=request.user))
            .exclude(state='resolved').values('event_id').annotate(total=Count('pk')).values_list('event_id','total'))
        results=[]
        for event in rows[:100]:
            role=roles[event.pk]
            try: state=event.eventstate
            except EventState.DoesNotExist: state=None
            count=counts.get(event.pk,0)
            results.append({'id':str(event.pk),'name':event.name,'role':role,'phase':s.phase(state),
                'ended_at':iso(state.ended_at) if state else None,'unresolved_count':count})
        sos_events = list(Membership.objects.filter(
            user=request.user, active=False, role='student', event__eventstate__ended_at__isnull=True
        ).exclude(event__owner=request.user).order_by('-event__created_at', '-event_id')
            .values_list('event_id', 'event__name')[:101])
        return Response({'results': results, 'truncated': len(rows)>100 or len(sos_events)>100,
                         'sos_only_events': [{'id':str(pk), 'name':name, 'role':'sos_only'}
                                             for pk,name in sos_events[:100]]})


class Snapshot(OperationsView):
    @transaction.atomic
    def get(self,request,event_id):
        event=get_object_or_404(Event.objects.select_for_update(),pk=event_id);role=role_for(event,request.user)
        state=EventState.objects.filter(event=event).first(); cases=s.visible_cases(event,request.user,role)
        priority=Case(When(state='resolved',then=Value(1)),default=Value(0),output_field=IntegerField())
        rows=list(cases.annotate(priority=priority).order_by('priority','-sequence')[:51])
        members=Membership.objects.filter(event=event,active=True,role='student',user__is_active=True).exclude(user=event.owner)
        links=ParticipantSourceLink.objects.filter(source__event=event).select_related('source','member__user').order_by('created_at','id')
        if role=='student': links=links.filter(member__user=request.user)
        member_count=members.count() if role=='teacher' else 0
        source_count=event.sources.count() if event.owner_id==request.user.pk else 0
        link_count=links.count()
        return Response({'event_id':str(event.pk),'name':event.name,'role':role,'is_owner':event.owner_id==request.user.pk,
            'phase':s.phase(state),'event_revision':state.revision if state else 0,'event_revision_cursor':str(state.revision if state else 0),'ended_at':iso(state.ended_at) if state else None,
            'unresolved_count':cases.exclude(state='resolved').count(),'cases':[s.case_json(c) for c in rows[:50]],'cases_has_more':len(rows)>50,
            'members':[{'id':m.pk,'display_name':m.display_name,'disposition':m.disposition,'attendance_review_required':m.attendance_review_required} for m in members.order_by('pk')[:100]] if role=='teacher' else [],
            'members_total':member_count,'members_has_more':member_count>100,'members_truncated':member_count>100,
            'sources':[{'id':str(x.pk),'device_label':x.device_label,'kind':x.kind,'modality':x.modality,'enabled':x.enabled} for x in event.sources.order_by('created_at','id')[:100]] if event.owner_id==request.user.pk else [],
            'sources_total':source_count,'sources_has_more':source_count>100,'sources_truncated':source_count>100,
            'links':[s.link_json(x) for x in links[:100]],'links_total':link_count,'links_has_more':link_count>100,'links_truncated':link_count>100})


def cursor(request,name='before'):
    value=request.query_params.get(name)
    if value is None:return None
    if not value.isascii() or not value.isdigit() or len(value)>19 or not 0<int(value)<=9223372036854775807:
        raise ValidationError({'code':'invalid_cursor'})
    return int(value)


class Cases(OperationsView):
    @transaction.atomic
    def get(self,request,event_id):
        event=get_object_or_404(Event.objects.select_for_update(),pk=event_id);role=role_for(event,request.user)
        qs=s.visible_cases(event,request.user,role); unresolved=qs.exclude(state='resolved').count()
        state=request.query_params.get('state','open')
        if state not in ('open','resolved','all'):raise ValidationError({'code':'invalid_state'})
        if state=='open':qs=qs.exclude(state='resolved')
        elif state=='resolved':qs=qs.filter(state='resolved')
        before=cursor(request)
        if before is not None:qs=qs.filter(sequence__lt=before)
        rows=list(qs.order_by('-sequence')[:51])
        return Response({'results':[s.case_json(c) for c in rows[:50]],'has_more':len(rows)>50,
                         'next_cursor':rows[49].sequence if len(rows)>50 else None,'unresolved_count':unresolved})


class CaseDetail(OperationsView):
    @transaction.atomic
    def get(self,request,event_id,case_id):
        event=get_object_or_404(Event.objects.select_for_update(),pk=event_id);role=role_for(event,request.user)
        case=get_object_or_404(s.visible_cases(event,request.user,role),pk=case_id)
        qs=case.actions.order_by('-case_revision'); before=cursor(request)
        if before is not None:qs=qs.filter(case_revision__lt=before)
        rows=list(qs[:51])
        return Response({'case':s.case_json(case),'actions':[s.action_json(a) for a in rows[:50]],
                         'has_more':len(rows)>50,'next_cursor':rows[49].case_revision if len(rows)>50 else None})


class Commands(OperationsView):
    def post(self,request,event_id):
        raw=deepcopy(request.data); data=s.validate(deepcopy(raw))
        try:
            result=s.command(event_id,request.user,data)
        except (NotFound,Http404):
            if data['action']=='open_sos':
                from .models import SosAudit
                SosAudit.objects.get_or_create(event_id=event_id,actor=request.user,key=data['request_id'],kind='unauthorized')
            raise
        if result.get('rejected_closed_removed'):
            from django.conf import settings
            import re
            contact=settings.DEMO_EVENT_CONTACTS.get(str(event_id),'')
            phone=contact if isinstance(contact,str) and re.fullmatch(r'\+?[0-9]{7,15}',contact) else ''
            return Response({'code':'closed_removed','contact':'휴대폰 연락처에서 담당 교사를 찾아 전화하세요.','teacher_phone':phone},status=404)
        return Response({**result,'confirmation':confirmation(request.user,event_id,'operations',raw)})


class CaseDisplayed(OperationsView):
    def post(self,request,event_id,case_id):
        from .models import SosAudit
        event=get_object_or_404(Event,pk=event_id)
        if role_for(event,request.user)!='teacher':raise NotFound()
        case=get_object_or_404(SafetyCase,pk=case_id,event=event,origin='student_sos')
        SosAudit.objects.get_or_create(event_id=event_id,actor=request.user,key=case.pk,kind='teacher_displayed')
        return Response(status=204)


class Recovery(OperationsView):
    def post(self,request,event_id):
        data=request.data
        if not isinstance(data,dict) or set(data)!={'kind','command'} or data['kind']!='operations' or not isinstance(data['command'],dict):
            raise ValidationError({'code':'invalid_recovery'})
        raw=deepcopy(data['command']);command=s.validate(deepcopy(raw))
        result=s.recover(event_id,request.user,command)
        return Response({**result,'confirmation':confirmation(request.user,event_id,'operations',raw)})
