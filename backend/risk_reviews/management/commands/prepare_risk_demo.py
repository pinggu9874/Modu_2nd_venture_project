"""Add explicitly fictional results to a dedicated dashboard demo event."""
import json
import uuid
from django.core.management.base import BaseCommand, CommandError
from observations.models import Event
from risk_reviews.services import save_result


class Command(BaseCommand):
    def add_arguments(self, parser):
        parser.add_argument('--event', required=True)

    def handle(self, *args, **options):
        try:
            event=Event.objects.get(id=options['event'], name='[가상 시연] 가을 숲 체험')
        except (Event.DoesNotExist,ValueError):
            raise CommandError('Use the dedicated fictional dashboard event.')
        if not event.owner.username.startswith('input-view-') or event.sources.exclude(kind='development').exists():
            raise CommandError('Only dedicated development demo sources are allowed.')
        source=event.sources.filter(modality='location').order_by('created_at','id').first()
        if not source:raise CommandError('Create fictional location sources first.')
        observation=source.observations.order_by('received_at','id').first()
        if not observation:raise CommandError('Create fictional observations first.')
        ids={}
        for state,title,reason in [('candidate','[시험용] 현장 확인이 필요한 후보','limited_context'),
                                  ('insufficient','[시험용] 판단 자료 부족','input_unavailable'),
                                  ('failed','[시험용] 처리 실패 기록','adapter_failed'),
                                  ('not_connected','실제 AI 모델 미연결','model_not_connected')]:
            request_id=uuid.uuid5(event.id,'risk-demo-v1-'+state)
            result,_=save_result(event.id,event.owner,{
                'schema_version':'1.0','request_id':str(request_id),'adapter_version':'fixture-v1' if state!='not_connected' else 'disconnected-v1',
                'state':state,'title':title,'explanation':'화면과 교사 확인 절차를 시험하는 가상 기록입니다. 실제 위험 탐지 결과가 아닙니다.',
                'uncertainties':[reason],'evidence_ids':[str(observation.id)] if state=='candidate' else []})
            ids[state]=str(result.id)
        self.stdout.write(json.dumps({'result_ids':ids,'fixture_only':True}))
