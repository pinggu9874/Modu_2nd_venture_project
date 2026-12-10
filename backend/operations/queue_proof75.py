"""Verify a closed synthetic event's independently read phone receipts against stored server digests."""
from hashlib import sha256
from django.core.management.base import CommandError
from fieldops.models import FieldPacket, FieldAction
from observations.models import MediaChunk
from fieldwork.models import StudentSample

def server_rows(event):
    for pk,k,h in FieldPacket.objects.filter(binding__session__event=event).values_list('pk','kind','digest').iterator():yield str(pk),k,h
    for pk,h in MediaChunk.objects.filter(source__event=event).values_list('pk','digest').iterator():yield str(pk),'video',h
    for pk,k,h in StudentSample.objects.filter(share__event=event).values_list('pk','kind','digest').iterator():yield str(pk),'student_'+k,h

def fingerprint(rows):
    ordered=sorted(rows)
    return sha256(''.join('|'.join(row)+'\n' for row in ordered).encode('ascii')).hexdigest()

def verified_counts(event,phone):
    if not isinstance(phone,dict) or phone.get('event_id')!=str(event.pk) or phone.get('all_participating_devices_read') is not True:
        raise CommandError('모든 참가 시험 단말의 종료 후 판독이 필요합니다.')
    rows=phone.get('receipts');pending=phone.get('pending')
    if not isinstance(rows,list) or type(pending) is not int or pending<0 or any(not isinstance(r,list) or len(r)!=3 or not all(isinstance(x,str) for x in r) for r in rows):raise CommandError('원본 형식 오류')
    server=list(server_rows(event))
    if len(rows)!=len(set(tuple(r) for r in rows)) or sorted(map(tuple,rows))!=sorted(server):raise CommandError('영수증 집합 불일치')
    return dict(pending=pending,items=len(rows),digest=fingerprint(server))

def last_verified(event):
    last=FieldAction.objects.filter(event=event,command__action='demo75_queue_reconciliation').order_by('-created_at','-id').first()
    if last and fingerprint(server_rows(event))==last.result.get('digest'):
        return {'at':last.created_at,'pending':last.result['pending'],'items':last.result['items']}
    return None
