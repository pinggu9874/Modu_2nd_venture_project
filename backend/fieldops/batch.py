"""Versioned field endpoint. The single and v067 atomic batch contracts stay intact."""
import hashlib
import json
import re
from django.db import transaction
from rest_framework.exceptions import APIException,ValidationError,PermissionDenied
from rest_framework.response import Response
from observations.views import InputView
from observations.device_auth import IsDevicePrincipal, DeviceAuthentication
from observations.json_input import decode_json,InvalidJSONInput
from . import services as s

LIMIT=256*1024
def sha(raw):return hashlib.sha256(raw).hexdigest()

def packets(raw):
    envelope=decode_json(raw,max_bytes=LIMIT)
    s.keys(envelope,('packets',))
    values=envelope['packets']
    if not isinstance(values,list) or not 1<=len(values)<=16:s.bad('invalid_batch_count')
    # Capture the exact lexical slice for ordinary object inputs. Android submits original wire strings.
    text=raw.decode();pos=text.index('[')+1;decoder=json.JSONDecoder()
    items=[]
    for value in values:
        pos+=len(text[pos:])-len(text[pos:].lstrip())
        _,end=decoder.raw_decode(text,pos)
        wire=value.encode() if isinstance(value,str) else text[pos:end].encode()
        pos=end
        while pos<len(text) and text[pos] in ' \r\n\t,':pos+=1
        try:parsed=decode_json(wire)
        except InvalidJSONInput:parsed=None
        items.append((parsed,sha(wire)))
    return items

class DevicePacketBatch(InputView):
    authentication_classes=[DeviceAuthentication]
    permission_classes=[IsDevicePrincipal]

    @transaction.atomic
    def post(self,request,event_id,source_id):
        if request.content_type.split(';')[0]!='application/json':s.bad('batch_content_type')
        binding,cred=s.device_binding(request.user,event_id,source_id)
        if binding.source.kind!='meta_glasses' or binding.source.modality!='audio':raise PermissionDenied()
        raw=request.stream.read(LIMIT+1) if request.stream is not None else b''
        digest=sha(raw)
        if request.headers.get('X-Content-SHA256',digest)!=digest:s.bad('batch_digest_mismatch')
        try:items=packets(raw)
        except (InvalidJSONInput,ValueError,RecursionError):s.bad('invalid_batch')
        data=[x for x,_ in items]
        try:
            with transaction.atomic():
                results=s.ingest_bound(binding,cred,data,True)
            replies=[{**r,'status':'received','wire_sha256':wire} for r,(_,wire) in zip(results,items)]
        except (ValidationError,PermissionDenied,s.Conflict):
            # Common path is one DB bulk insert. Only a mixed batch needs per-item savepoints.
            replies=[]
            for packet,wire in items:
                try:
                    with transaction.atomic():
                        result=s.ingest_bound(binding,cred,[packet],True)[0]
                    replies.append({**result,'status':'received','wire_sha256':wire})
                except (ValidationError,PermissionDenied,s.Conflict) as ex:
                    reason=ex.detail.get('code','invalid_packet') if isinstance(ex.detail,dict) else 'scope_denied'
                    replies.append({'request_id':packet.get('request_id') if isinstance(packet,dict) and isinstance(packet.get('request_id'),str) and len(packet['request_id'])==36 else None,
                        'status':'rejected','http_status':ex.status_code,'code':str(reason),'wire_sha256':wire})
        return Response({'version':2,'wire_sha256':digest,'receipts':replies})
