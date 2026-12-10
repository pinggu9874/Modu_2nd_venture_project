"""Ended-event teacher report. Fetch scalar metadata only; never fetch audio or video payloads."""
from bisect import bisect_right
from django.conf import settings
from django.db.models import Count
from django.http import Http404
from django.shortcuts import get_object_or_404, render
from rest_framework.response import Response
from fieldops.models import FieldPacket, FieldAction, OfflineRecord
from fieldops.services import distance
from fieldwork.models import StudentSample
from enrollment.models import EnrollmentReceipt
from gatherings.models import EventState, Membership, Round, RosterChange
from gatherings.services import role_for
from observations.models import Event, MediaChunk
from observations.views import InputView
from .models import SafetyCase, SosAudit
from .queue_proof75 import last_verified
from .report_details79 import consistent_read

def latency(t,origin):
    return round((t-origin).total_seconds(),1) if t and origin else None

def counts(query):
    return {r['kind']:r['n'] for r in query.values('kind').annotate(n=Count('pk'))}

def location_counts(event,packets,students):
    plans=list(FieldAction.objects.filter(event=event,command__action='publish_plan').order_by('created_at','id').values_list('created_at','command'))
    times=[t for t,_ in plans]
    uncertain=outside=total=0
    def assess(measured,received,pos,untrusted):
        nonlocal uncertain,outside,total
        total+=1
        if untrusted or pos.get('accuracy_m',100001)>100 or not 0<=(received-measured).total_seconds()<=30:
            uncertain+=1
            return
        idx=bisect_right(times,measured)-1
        zone=plans[idx][1]['data'].get('zone') if idx>=0 else None
        if zone and distance(pos,zone)-pos['accuracy_m']>zone['radius_m']:outside+=1
    for row in packets.filter(kind='location').values_list('observed_at','received_at','payload','clock_skew').iterator():assess(*row)
    for t,r,p,disp in students.filter(kind='location').values_list('observed_at','received_at','payload','disposition').iterator():assess(t,r,p,disp!='accepted')
    return dict(samples=total,uncertain=uncertain,outside=outside)

class EventReport(InputView):
    @consistent_read
    def get(self,request,event_id):
        event=get_object_or_404(Event,pk=event_id)
        if role_for(event,request.user)!='teacher':raise Http404
        state=EventState.objects.filter(event=event,ended_at__isnull=False).first()
        if not state:return Response({'code':'event_active'},status=409)
        printable=str(event.pk) in getattr(settings,'SYNTHETIC_REPORT_EVENT_IDS',())
        if set(request.query_params)-{'print'} or request.query_params.get('print','1')!='1':return Response({'code':'invalid_report_parameters'},status=400)
        if 'print' in request.query_params and not printable:raise Http404
        members=Membership.objects.filter(event=event,role='student')
        packets=FieldPacket.objects.filter(binding__session__event=event)
        students=StudentSample.objects.filter(share__event=event)
        channels=counts(packets);channels['video']=MediaChunk.objects.filter(source__event=event).count()
        roster=list(RosterChange.objects.filter(event=event).values_list('member__display_name','kind','created_at'))
        for name,when in EnrollmentReceipt.objects.filter(invitation__event=event,command__action='revoke').values_list('invitation__display_name','created_at'):
            roster.append((name,'명단 해제',when))
        data=dict(event=event.name,created=event.created_at,start=state.activity_started_at,end=state.ended_at,participants=members.count(),active=members.filter(active=True).count(),
            audits=SosAudit.objects.filter(event_id=event.pk).order_by('created_at').values_list('kind','created_at'),
            roster=sorted(roster,key=lambda row:row[2]),
            channels=channels,students=counts(students),offline=OfflineRecord.objects.filter(event=event).count(),
            location=location_counts(event,packets,students),queue=last_verified(event),printable=printable,print_mode='print' in request.query_params)
        from .report_details79 import details
        from django.utils import timezone
        from fieldops.views import device_status
        data['device_status']=device_status(event)
        data.update(details(event))
        with timezone.override('Asia/Seoul'):
            res=render(request,'operations/end_report75.html',data)
        res['Cache-Control']='private, no-store';res['X-Content-Type-Options']='nosniff'
        res['Referrer-Policy']='no-referrer'
        res['Content-Security-Policy']="default-src 'none'; style-src 'unsafe-inline'; script-src 'none'; frame-ancestors 'self'; base-uri 'none'; form-action 'none'"
        return res

