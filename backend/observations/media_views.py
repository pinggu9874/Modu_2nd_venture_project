import hashlib
import hmac
import re
from django.db import connection, transaction
from django.db.models import F, Sum, Count
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.exceptions import AuthenticationFailed, PermissionDenied, ValidationError, APIException
from rest_framework.parsers import BaseParser
from rest_framework.response import Response
from gatherings.models import EventState
from .device_auth import IsDevicePrincipal, DeviceAuthentication, eligible
from .models import Event, Source, DeviceCredential, MediaChunk
from .views import InputView
from .services import Conflict
from .media_wire import MAX_PACKET, parse_packet
from fieldops import storage,blobs
from fieldops.models import FieldPacket, ChannelBinding

class QuotaExceeded(APIException):
    status_code=507
    default_detail={'code':'media_storage_limit_preserve_existing'}

class PacketParser(BaseParser):
    media_type='application/vnd.student-safety.hevc'
    def parse(self,stream,media_type=None,parser_context=None):
        raw=stream.read(MAX_PACKET+1)
        try: parse_packet(raw)
        except (ValueError,TypeError): raise ValidationError({'code':'invalid_media_packet'})
        return raw

def receipt(row,created=False):
    return {'protocol':'SSV1','id':str(row.id),'event_id':str(row.source.event_id),'source_id':str(row.source_id),
            'stream_id':str(row.stream_id),'sequence':row.sequence,'sha256':row.digest,'bytes':row.size,
            'frames':row.frames,'terminal':row.terminal,'created':created}

class DeviceMedia(InputView):
    authentication_classes=[DeviceAuthentication]
    permission_classes=[IsDevicePrincipal]
    parser_classes=[PacketParser]
    def get(self,request,event_id,source_id):
        if request.user.source_id != source_id: raise PermissionDenied('Credential scope mismatch.')
        source=get_object_or_404(Source,id=source_id,event_id=event_id)
        if source.modality != 'video' or source.kind not in ('meta_glasses','development'): raise PermissionDenied('Video source required.')
        own=storage.usage('source:'+str(source_id));evt=storage.usage('event:'+str(event_id));glob=storage.usage('global');limits=storage.limits()
        used=own.media_bytes;limit=limits['MEDIA_SOURCE_LIMIT_BYTES'];warn=limit*102//128
        remaining=max(0,min(limit-used,limits['EVENT_STORAGE_LIMIT_BYTES']-evt.total,limits['TOTAL_STORAGE_LIMIT_BYTES']-glob.total))
        closed=EventState.objects.filter(event=source.event,ended_at__isnull=False).exists()
        blocked=remaining==0 or own.media_packets>=limits['MEDIA_SOURCE_PACKETS'] or glob.media_packets>=limits['MEDIA_TOTAL_PACKETS'] or not storage.free_ok(limits)
        # Report only this source's counts; do not expose other event/device statistics.
        return Response({'protocol':'media-capacity-v056','event_id':str(event_id),'source_id':str(source_id),
            'retained_bytes':used,'retained_packets':own.media_packets,'source_limit_bytes':limit,
            'warning_bytes':warn,'remaining_bytes':remaining,
            'level':'BLOCKED' if blocked else 'WARNING' if used>=warn else 'NORMAL',
            'new_capture_allowed':not closed and not blocked,'event_closed':closed,'automatic_deletion':False,
            'terminal_reserve_max_bytes':3100000})
    def post(self,request,event_id,source_id):
        if request.user.source_id != source_id: raise PermissionDenied('Credential scope mismatch.')
        if request.headers.get('Content-Encoding','identity') != 'identity': raise ValidationError('Encoding unsupported.')
        raw=request.data
        try: stream,seq,terminal,frames=parse_packet(raw)
        except (ValueError,TypeError): raise ValidationError({'code':'invalid_media_packet'})
        digest=hashlib.sha256(raw).hexdigest()
        given=request.headers.get('X-Content-SHA256','')
        if not re.fullmatch('[0-9a-f]{64}',given) or not hmac.compare_digest(digest,given): raise ValidationError({'code':'digest_mismatch'})
        with transaction.atomic():
            # Same lock order as event closure and credential rotation.
            from fieldops.services import read_event_lock
            read_event_lock(event_id)
            source=get_object_or_404(Source.objects.select_for_update(),id=source_id,event_id=event_id)
            credential=get_object_or_404(DeviceCredential.objects.select_for_update(of=('self',)).select_related('source__event__owner'),id=request.user.credential_id,source=source)
            if not eligible(credential,timezone.now()): raise AuthenticationFailed('Invalid device credential.')
            if source.modality != 'video' or source.kind not in ('meta_glasses','development'): raise PermissionDenied('Video source required.')
            rows=MediaChunk.objects.filter(source=source,stream_id=stream)
            old=rows.filter(sequence=seq).first()
            if old:
                if old.digest != digest or blobs.media_raw(old) != raw: raise Conflict({'code':'media_identity_conflict'})
                # Exact retries after closure may acknowledge existing bytes, never create new ones.
                return Response(receipt(old),status=200)
            previous=rows.order_by('-sequence').first()
            if seq != (previous.sequence+1 if previous else 0) or (previous and previous.terminal): raise Conflict({'code':'media_sequence_conflict'})
            if EventState.objects.filter(event=source.event,ended_at__isnull=False).exists() and not terminal: raise Conflict({'code':'event_closed'})
            if terminal and previous is None: raise Conflict({'code':'empty_stream'})
            if not terminal and ChannelBinding.objects.filter(source=source,session__ended_at__isnull=False).exists():raise Conflict({'code':'capture_session_closed'})
            from fieldops.profiles import permitted
            if not terminal and not permitted(source.event,ChannelBinding.objects.filter(source=source).values_list('session_id',flat=True).first()):
                raise Conflict({'code':'device_storage_preflight_required'})
            if not storage.reserve(event_id,source_id,len(raw),1,'media',terminal):
                raise QuotaExceeded()
            stored=raw
            if blobs.root():
                if blobs.store_blob(raw)!=digest:raise OSError('media integrity failure')
                stored=b''
            row=MediaChunk.objects.create(source=source,device_credential=credential,stream_id=stream,sequence=seq,digest=digest,size=len(raw),frames=len(frames),terminal=terminal,packet=stored)
            return Response(receipt(row,True),status=201)

class TeacherMediaReceipt(InputView):
    """Owner-only exact digest reconciliation; no raw media exposed by this route."""
    def post(self,request,event_id,source_id):
        source=self.source(event_id,source_id)
        if request.headers.get('X-Workflow-Actor') != str(request.user.pk): raise PermissionDenied('Actor required.')
        from rest_framework import serializers
        from .serializers import StrictSerializer
        class Lookup(StrictSerializer):
            stream_id=serializers.UUIDField()
            sequence=serializers.IntegerField(min_value=0,max_value=1000000)
            sha256=serializers.RegexField('^[0-9a-f]{64}$')
        s=Lookup(data=request.data);s.is_valid(raise_exception=True);v=s.validated_data
        row=MediaChunk.objects.filter(source=source,stream_id=v['stream_id'],sequence=v['sequence']).first()
        if row is None: return Response({'state':'unconfirmed'})
        if row.digest != v['sha256']: raise Conflict({'code':'media_identity_conflict'})
        return Response({'state':'received','receipt':receipt(row)})
