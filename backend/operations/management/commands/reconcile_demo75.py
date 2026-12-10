from pathlib import Path
import json,uuid
from django.conf import settings
from django.core.management.base import BaseCommand,CommandError
from django.db import transaction
from observations.models import Event
from gatherings.models import EventState
from fieldops.models import FieldAction
from operations.queue_proof75 import verified_counts
class Command(BaseCommand):
    help='Import local synthetic end-of-event device readback; never send a media body or coordinate.'
    def add_arguments(self,p):p.add_argument('event');p.add_argument('manifest')
    @transaction.atomic
    def handle(self,*args,**opts):
        eid=opts['event']
        if eid not in settings.SYNTHETIC_REPORT_EVENT_IDS:raise CommandError('합성 행사 허용 목록 확인 필요')
        event=Event.objects.select_for_update().get(pk=eid)
        if not EventState.objects.filter(event=event,ended_at__isnull=False).exists():raise CommandError('행사 진행 중')
        p=Path(opts['manifest'])
        if p.stat().st_size>32*1024*1024:raise CommandError('검증 파일 32 MiB 초과')
        result=verified_counts(event,json.loads(p.read_text('utf-8-sig')))
        FieldAction.objects.create(event=event,actor=event.owner,request_id=uuid.uuid4(),digest=result['digest'],command={'action':'demo75_queue_reconciliation','method':'local_teacher_attested_readback'},result=result)
        self.stdout.write(f"확인 영수증 {result['items']} · 미처리 {result['pending']}")
