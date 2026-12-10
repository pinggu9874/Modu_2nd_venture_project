from django.core.management.base import BaseCommand,CommandError
from django.db import connection,transaction
from db_access.policy import apply,PolicyError,HISTORY

class Command(BaseCommand):
    help='Apply explicit PostgreSQL runtime ACLs and immutable history guards; never changes records.'
    def add_arguments(self,parser):parser.add_argument('--apply',action='store_true')
    def handle(self,*args,**options):
        if not options['apply']:raise CommandError('--apply required; use check_runtime_db for read-only verification')
        if connection.vendor!='postgresql':raise CommandError('PostgreSQL required')
        try:
            with transaction.atomic(),connection.cursor() as c:apply(c)
        except Exception as exc:
            raise CommandError(str(exc) if isinstance(exc,PolicyError) else 'Policy transaction failed: '+type(exc).__name__) from None
        self.stdout.write(f'DB role policy applied: {len(HISTORY)} append-only history tables; row content unchanged.')
