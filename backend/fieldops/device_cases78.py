"""Bounded teacher-device history pages; never marks a case read or acknowledged."""
from django.core import signing
from django.db import transaction
from django.utils import timezone
from rest_framework.response import Response
from rest_framework.exceptions import PermissionDenied
from observations.views import InputView
from observations.device_auth import DeviceAuthentication,IsDevicePrincipal
from operations.models import SafetyCase
from . import services as s

class DeviceCases78(InputView):
    authentication_classes=[DeviceAuthentication]
    permission_classes=[IsDevicePrincipal]
    @transaction.atomic
    def get(self,request,event_id,source_id):
        b,_=s.device_binding(request.user,event_id,source_id)
        if b.source.modality!='location' or b.session.ended_at or s.closed(b.session.event):raise PermissionDenied()
        rows=SafetyCase.objects.filter(event_id=event_id).select_related('member')
        token=request.query_params.get('cursor')
        high=rows.order_by('-sequence').values_list('sequence',flat=True).first() or 0
        before=high+1
        if token:
            if len(token)>1024:s.bad('invalid_cursor')
            try:c=signing.loads(token,salt='device-cases78',max_age=300)
            except signing.BadSignature:s.bad('expired_or_invalid_cursor')
            if c.get('event')!=str(event_id) or c.get('session')!=str(b.session_id) or c.get('source')!=str(source_id):raise PermissionDenied()
            high=c['high'];before=c['before']
        page=list(rows.filter(sequence__lte=high,sequence__lt=before).order_by('-sequence')[:51])
        next_token=signing.dumps(dict(event=str(event_id),session=str(b.session_id),source=str(source_id),high=high,before=page[49].sequence),salt='device-cases78',compress=True) if len(page)>50 else None
        return Response(dict(event_id=str(event_id),session_id=str(b.session_id),server_time=s.iso(timezone.now()),
            ceiling=str(high),has_more=bool(next_token),next_cursor=next_token,
            results=[dict(id=str(x.pk),sequence=str(x.sequence),name=x.member.display_name,origin=x.origin,state=x.state,
            received_at=s.iso(x.received_at),removed=x.opened_while_removed,removed_at=s.iso(x.roster_removed_at)) for x in page[:50]],
            advisory='조회 중 생긴 새 사건은 처음부터 새로고침하세요. 조회는 인지·직접 확인이 아닙니다.'))
