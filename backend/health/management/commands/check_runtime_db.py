import json
from django.core.management.base import BaseCommand,CommandError
from django.db import connection
from db_access.policy import verify,PolicyError

class Command(BaseCommand):
    help='Fail closed unless this direct DB login has the exact runtime policy.'
    def handle(self,*args,**options):
        if connection.vendor!='postgresql':raise CommandError('PostgreSQL required')
        try:
            with connection.cursor() as c:result=verify(c)
        except Exception as exc:
            raise CommandError(str(exc) if isinstance(exc,PolicyError) else 'Runtime DB verification failed: '+type(exc).__name__) from None
        self.stdout.write(json.dumps(result))
