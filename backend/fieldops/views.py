import uuid
from datetime import timedelta
import hashlib,io
from django.db import transaction
from django.db.models import Sum
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.response import Response
from rest_framework.exceptions import ParseError, PermissionDenied
from observations.views import InputView, BoundedJSONParser
from observations.json_input import MAX_JSON_BYTES
from observations.device_auth import IsDevicePrincipal, DeviceAuthentication
from observations.models import Event, MediaChunk
from .models import FieldState, CaptureSession, ChannelBinding, FieldPacket, FieldAction
from . import services as s
from .blobs import field_payload

def summary_cmd(x):
    d=x.command
    if d.get('action')=='register_clothing':return {**d,'data':{k:v for k,v in d['data'].items() if k!='rgb48'}}
    return d


def device_status(event):
    now=timezone.now()
    rows=FieldPacket.objects.filter(binding__session__event=event,kind='status',clock_skew=False).select_related('binding__session').order_by('binding_id','-observed_at','-id').distinct('binding_id')[:101]
    return [{'source_id':str(row.binding_id),'label':row.binding.session.label,
             'observed_at':s.iso(row.observed_at),'age_seconds':max(0,(now-row.observed_at).total_seconds()),
             'stale':now-row.observed_at>timedelta(seconds=60),
             'phone':row.payload,'glasses_battery_percent':row.payload.get('glasses_battery_percent'),
             'phone_temperature_c':row.payload['phone_temperature_deci_c']/10 if 'phone_temperature_deci_c' in row.payload else None} for row in rows]

class WireParser(BoundedJSONParser):
    def parse(self,stream,media_type=None,parser_context=None):
        raw=stream.read(MAX_JSON_BYTES+1);d=super().parse(io.BytesIO(raw),media_type,parser_context)
        parser_context['request'].field_wire_sha=hashlib.sha256(raw).hexdigest()
        return d

def wire_payload(request):
    body = request.data
    digest = getattr(request, 'field_wire_sha', None)
    if digest is None:
        # DRF skips the parser when the request has no body.
        raise ParseError({'code': 'empty_body'})
    return body, digest


class Snapshot(InputView):
    def get(self,request,event_id):
        event=get_object_or_404(Event,pk=event_id);s.teacher(event,request.user)
        state=FieldState.objects.filter(event=event).first()
        sessions=list(CaptureSession.objects.filter(event=event).order_by('-started_at')[:101])
        actions=list(FieldAction.objects.filter(event=event).order_by('-id')[:101])
        rows=[{'id':x.pk,'actor_id':x.actor_id,'created_at':s.iso(x.created_at),'command':summary_cmd(x),'result':x.result} for x in actions[:100]]
        return Response({'event_id':str(event.pk),'server_time':s.iso(timezone.now()),'closed':s.closed(event),'revision':state.revision if state else 0,
            'mode':state.mode if state else 'preparation','plan':state.plan if state else {},'sessions':[s.session_json(x) for x in sessions[:100]],
            'sessions_has_more':len(sessions)>100,'locations':s.locations(event),'student_locations':s.student_locations(event),'notices':s.notices(event,request.user),
            'students':list(s.Membership.objects.filter(event=event,active=True,role='student',user__is_active=True).values('id','display_name')[:100]),
            'history':rows,'history_has_more':len(actions)>100,'ai_state':'not_connected',
            'device_status':device_status(event),
            'stored_bytes':FieldPacket.objects.filter(binding__session__event=event).aggregate(n=Sum('size'))['n'] or 0})

class History(InputView):
    def get(self,request,event_id):
        event=get_object_or_404(Event,pk=event_id);s.teacher(event,request.user)
        before=request.query_params.get('before');qs=FieldAction.objects.filter(event=event)
        if before:
            if not before.isascii() or not before.isdigit() or len(before)>18:s.bad('invalid_cursor')
            qs=qs.filter(id__lt=int(before))
        rows=list(qs.order_by('-id')[:101])
        return Response({'results':[{'id':x.id,'created_at':s.iso(x.created_at),'actor_id':x.actor_id,'command':summary_cmd(x),'result':x.result} for x in rows[:100]],'next_cursor':rows[99].id if len(rows)>100 else None})

class Clothing(InputView):
    @transaction.atomic
    def post(self,request,event_id,member_id):
        event=get_object_or_404(Event.objects.select_for_update(),pk=event_id);s.teacher(event,request.user)
        if request.headers.get('X-Workflow-Actor')!=str(request.user.pk):raise PermissionDenied()
        s.keys(request.data,('request_id',));req=s.uid(request.data['request_id'])
        row=FieldAction.objects.filter(event=event,command__action='register_clothing',command__data__member_id=member_id).order_by('-id').first()
        if not row:return Response({'registered':False,'previous_id':None})
        cmd={'action':'read_clothing','member_id':member_id,'version':str(row.request_id)};h=s.digest(cmd)
        old=FieldAction.objects.filter(actor=request.user,request_id=req).first()
        if old and (old.event_id!=event.pk or old.digest!=h):raise s.Conflict('request_reused')
        if not old:FieldAction.objects.create(event=event,actor=request.user,request_id=req,digest=h,command=cmd,result={'version':str(row.request_id)})
        registered_day=timezone.localdate(row.created_at)
        return Response({'registered':True,'previous_id':str(row.request_id),'rgb48':row.command['data']['rgb48'],'description':row.command['data']['description'],'created_at':s.iso(row.created_at),
                         'registered_day':registered_day.isoformat(),'current_day':registered_day==timezone.localdate(),'timezone':'Asia/Seoul'})

class StudentRequests(InputView):
    def member(self,event,user):
        if s.role_for(event,user)!='student':raise PermissionDenied()
        return get_object_or_404(s.Membership,event=event,user=user,role='student',active=True)
    def get(self,request,event_id):
        event=get_object_or_404(Event,pk=event_id);m=self.member(event,request.user);out=[]
        if not s.closed(event):
            for a in FieldAction.objects.filter(event=event,command__action='listen_request',command__data__member_id=m.pk).order_by('-id')[:20]:
                v=a.command['data'];rid=str(a.request_id)
                if s.instant(v['expires_at'])<=timezone.now():continue
                if FieldAction.objects.filter(event=event,command__action='stop_listen',command__data__request_id=rid).exists():continue
                state=FieldAction.objects.filter(event=event,actor=request.user,command__action='respond_listen',command__data__target=rid).order_by('-id').first()
                out.append({'id':rid,'reason':v['reason'],'expires_at':v['expires_at'],'state':state.command['data']['state'] if state else 'requested'})
        state=FieldState.objects.filter(event=event).first();plan=state.plan if state else {}
        own={k:v for k,v in plan.items() if k in ('title','place','instructions','due_at','version','published_at')}
        own['my_group']=next((g['name'] for g in plan.get('groups',[]) if m.pk in g['members']),None)
        return Response({'requests':out,'media_connected':False,'plan':own,'mode':state.mode if state else 'preparation'})

class Commands(InputView):
    parser_classes=[WireParser]
    def post(self,request,event_id):
        if request.headers.get('X-Workflow-Actor')!=str(request.user.pk):raise PermissionDenied('Actor header required.')
        body, wire = wire_payload(request)
        result = s.command(event_id, request.user, body)
        return Response({**result, 'wire_sha256': wire})

class Recovery(InputView):
    parser_classes=[WireParser]
    def post(self,request,event_id):
        event=get_object_or_404(Event,pk=event_id);role=s.role_for(event,request.user)
        if request.headers.get('X-Workflow-Actor')!=str(request.user.pk):raise PermissionDenied()
        body, wire = wire_payload(request)
        d=s.validate_command(body)
        if role!='teacher' and d['action']!='respond_listen':raise PermissionDenied()
        row=FieldAction.objects.filter(event=event,actor=request.user,request_id=d['request_id']).first();h=s.digest(d)
        if row and row.digest!=h:raise s.Conflict('request_reused')
        result=row.result if row else {'state':'not_recorded','event_id':str(event.pk),'actor_id':request.user.pk,'request_id':d['request_id'],'command_digest':h}
        return Response({**result,'wire_sha256':wire})

BATCH_MEDIA = 'application/vnd.student-safety.audio-batch+json'
MAX_BATCH_BYTES = MAX_JSON_BYTES


class AudioBatchParser(BoundedJSONParser):
    media_type = BATCH_MEDIA

    def parse(self, stream, media_type=None, parser_context=None):
        from observations.json_input import decode_json, InvalidJSONInput
        from rest_framework.exceptions import ParseError
        encoding = (parser_context or {}).get('encoding', 'utf-8')
        try:
            envelope = decode_json(stream.read(MAX_BATCH_BYTES+1), encoding)
            s.keys(envelope, ('version', 'packets'))
            s.integer(envelope['version'], 1, 1)
            wires = envelope['packets']
            if not isinstance(wires, list) or not 1 <= len(wires) <= s.MAX_AUDIO_BATCH:
                s.bad('invalid_batch_count')
            if not all(isinstance(w, str) for w in wires):
                s.bad('invalid_batch_wire')
            raw = [w.encode('utf-8') for w in wires]
            return [(decode_json(w), hashlib.sha256(w).hexdigest()) for w in raw]
        except InvalidJSONInput:
            raise ParseError('Invalid audio batch JSON.')


class DevicePackets(InputView):
    authentication_classes=[DeviceAuthentication]
    permission_classes=[IsDevicePrincipal]
    parser_classes=[WireParser, AudioBatchParser]
    def post(self,request,event_id,source_id):
        if request.content_type.split(';', 1)[0].lower() == BATCH_MEDIA:
            items = request.data
            if not isinstance(items, list) or not items:
                s.bad('empty_audio_batch')
            results = s.ingest_packets(request.user, event_id, source_id, [d for d,_ in items], audio_batch=True)
            return Response({'version':1, 'receipts':[{**r, 'wire_sha256':wire} for r,(_,wire) in zip(results,items)]})
        body, wire = wire_payload(request)
        result = s.ingest(request.user, event_id, source_id, body)
        return Response({**result, 'wire_sha256': wire})

class DeviceFeed(InputView):
    authentication_classes=[DeviceAuthentication]
    permission_classes=[IsDevicePrincipal]
    @transaction.atomic
    def get(self,request,event_id,source_id):
        b,cred=s.device_binding(request.user,event_id,source_id)
        from .offline import grant
        from .profiles import selected
        # Only explicitly teacher-bound location source receives the teacher event feed.
        if b.source.modality!='location':raise PermissionDenied()
        event=b.session.event
        return Response({'event_id':str(event.pk),'source_id':str(source_id),'session_id':str(b.session_id),'server_time':s.iso(timezone.now()),
            'clock_anchor_version':1,
            'capabilities':{'field_protocol':71,'audio_batch':{'version':2,'max_pieces':16,'max_bytes':262144},
                'legacy_batch':{'compatibility_only':True,'max_bytes':32768,'atomic':True},
                'storage_start':True,'offline_policy':'channel_lease'},
            'storage_profile':selected(event),'offline_grant':grant(b,cred),'video_source_id':str(b.session.channels.filter(source__modality='video').values_list('source_id',flat=True).first() or ''),
            'collect_allowed':not b.session.ended_at and not s.closed(event),'notices':s.notices(event,b.session.teacher) if not b.session.ended_at and not s.closed(event) else []})
    @transaction.atomic
    def post(self,request,event_id,source_id):
        readback=isinstance(request.data,dict) and set(request.data)=={'lookup_notice_receipt'}
        b,_=s.device_binding(request.user,event_id,source_id,mutates_event=not readback)
        if b.source.modality!='location':raise PermissionDenied()
        if readback:
            from .notice_receipts83 import lookup
            return Response(lookup(b,request.data['lookup_notice_receipt']))
        d=s.validate_command(request.data)
        if b.session.ended_at or s.closed(b.session.event):raise PermissionDenied('Capture closed.')
        if d['action']!='ack_notice' or d['data']['stage']=='human_ack':raise PermissionDenied('Human confirmation requires teacher session.')
        return Response(s.command(event_id,b.session.teacher,d))

class PacketRead(InputView):
    @transaction.atomic
    def post(self,request,event_id,packet_id):
        event=get_object_or_404(Event.objects.select_for_update(),pk=event_id);s.teacher(event,request.user)
        if request.headers.get('X-Workflow-Actor')!=str(request.user.pk):raise PermissionDenied()
        s.keys(request.data,('request_id','reason'));s.uid(request.data['request_id']);s.text(request.data['reason'],300)
        p=get_object_or_404(FieldPacket,pk=packet_id,binding__session__event=event)
        cmd={'action':'read_packet','packet_id':str(p.pk),**request.data};h=s.digest(cmd)
        row=FieldAction.objects.filter(actor=request.user,request_id=request.data['request_id']).first()
        if row and (row.event_id!=event.pk or row.digest!=h):raise s.Conflict('request_reused')
        if not row:FieldAction.objects.create(event=event,actor=request.user,request_id=request.data['request_id'],digest=h,command=cmd,result={'packet_id':str(p.pk),'access':'read'})
        return Response({'packet_id':str(p.pk),'kind':p.kind,'payload':field_payload(p.payload),'observed_at':s.iso(p.observed_at),'clock_skew':p.clock_skew})

class Packets(InputView):
    def get(self,request,event_id):
        event=get_object_or_404(Event,pk=event_id);s.teacher(event,request.user)
        qs=FieldPacket.objects.filter(binding__session__event=event).order_by('-received_at','-id')
        session=request.query_params.get('session_id')
        if session:qs=qs.filter(binding__session_id=s.uid(session))
        # Metadata only; raw access is separately audited by PacketRead.
        rows=list(qs[:101])
        return Response({'results':[{'id':str(p.pk),'source_id':str(p.binding_id),'kind':p.kind,'observed_at':s.iso(p.observed_at),'received_at':s.iso(p.received_at),'size':p.size,'digest':p.digest,'clock_skew':p.clock_skew} for p in rows[:100]],'has_more':len(rows)>100})
