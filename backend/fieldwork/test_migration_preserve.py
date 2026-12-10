import hashlib
from django.db import connection
from django.db.migrations.executor import MigrationExecutor
from django.db.migrations.exceptions import IrreversibleError
from django.test import TransactionTestCase
from . import tests as fixture
from .models import StudentSample

class ProtectedMigrationRollback(TransactionTestCase):
    setUp=fixture.FieldWorkTests.setUp
    start=fixture.FieldWorkTests.start
    post=fixture.FieldWorkTests.post
    sample=fixture.FieldWorkTests.sample
    send=fixture.FieldWorkTests.send

    def test_reverse_refuses_to_drop_student_original(self):
        share,_=self.start()
        body=self.sample(share,kind='audio')
        self.send(share,body)
        old=StudentSample.objects.get()
        content=hashlib.sha256(bytes(old.pcm_bytes)).hexdigest()
        try:
            with self.assertRaises(IrreversibleError):
                MigrationExecutor(connection).migrate([('fieldwork','0002_student_clock')])
        finally:
            MigrationExecutor(connection).migrate([('fieldwork','0003_student_pcm')])
        saved=StudentSample.objects.get(pk=old.pk)
        self.assertEqual(hashlib.sha256(bytes(saved.pcm_bytes)).hexdigest(),content)
        self.assertEqual((saved.digest,saved.wire_sha256),(old.digest,old.wire_sha256))

    def test_empty_reversible_then_upgrade(self):
        try:
            MigrationExecutor(connection).migrate([('fieldwork','0001_initial')])
        finally:
            MigrationExecutor(connection).migrate([('fieldwork','0003_student_pcm')])
        self.assertEqual(StudentSample.objects.count(),0)

