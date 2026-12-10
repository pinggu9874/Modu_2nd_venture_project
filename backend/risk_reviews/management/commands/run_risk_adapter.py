import json
from django.contrib.auth import get_user_model
from django.core.management.base import BaseCommand, CommandError
from django.http import Http404
from rest_framework.exceptions import APIException
from risk_reviews.runner import run_adapter, run_json


class Command(BaseCommand):
    help = 'Run a local disconnected/explicit fixture adapter. Never starts a real model.'

    def add_arguments(self, parser):
        parser.add_argument('--event',required=True)
        parser.add_argument('--owner',required=True)
        parser.add_argument('--request-id',required=True)
        parser.add_argument('--source',action='append',default=[])
        parser.add_argument('--mode',choices=['disconnected','fixture'],default='disconnected')
        parser.add_argument('--scenario',choices=['none','candidate','failure'],default='none')

    def handle(self,*args,**options):
        try:
            owner=get_user_model().objects.get(username=options['owner'],is_active=True)
            run,created=run_adapter(options['event'],owner,{'request_id':options['request_id'],
                'source_ids':options['source'],'mode':options['mode'],'scenario':options['scenario']})
        except (get_user_model().DoesNotExist,APIException,Http404,ValueError) as e:
            raise CommandError(str(e))
        self.stdout.write(json.dumps({**run_json(run),'created':created},ensure_ascii=False))
