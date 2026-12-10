"""Additive migration proof on an isolated test database, never a user DB."""
import uuid
from django.db import connection
from django.db.migrations.executor import MigrationExecutor
from django.test import TransactionTestCase
from django.utils import timezone


class ParticipationMigrationPreservationTests(TransactionTestCase):
    def test_existing_members_targets_snapshots_receipts_and_audits_preserved(self):
        executor = MigrationExecutor(connection)
        leaves = executor.loader.graph.leaf_nodes()
        old_target = [('gatherings', '0005_eventstate_closure_snapshot_eventstate_ended_at')]
        try:
            executor.migrate(old_target)
            apps = executor.loader.project_state(old_target).apps
            U = apps.get_model('auth', 'User')
            teacher = U.objects.create(username='migration-v039-teacher')
            student = U.objects.create(username='migration-v039-student')
            Event = apps.get_model('observations', 'Event')
            event = Event.objects.create(owner=teacher, name='Synthetic migration preservation')
            Member = apps.get_model('gatherings', 'Membership')
            member = Member.objects.create(event=event, user=student, role='student', display_name='기존 합성 학생', active=False, disposition='departed', join_invitation_id=uuid.uuid4())
            Round = apps.get_model('gatherings', 'Round')
            frozen = {'version': 'historical', 'counts': {'confirmed': 1}, 'targets': [{'name': '기존 합성 학생', 'confirmed': True}]}
            rd = Round.objects.create(event=event, number=1, instruction='Keep history', place='Gate', status='completed', created_by=teacher, closed_at=timezone.now(), completion_snapshot=frozen)
            Target = apps.get_model('gatherings', 'Target')
            target = Target.objects.create(round=rd, member=member, display_name='이전 이름', disposition='departed', confirmed_at=timezone.now(), confirmed_by=teacher, acknowledged_at=timezone.now())
            State = apps.get_model('gatherings', 'EventState')
            State.objects.create(event=event, revision=8, activity_started_at=timezone.now(), ended_at=timezone.now(), closure_snapshot={'round': str(rd.pk), 'snapshot': frozen})
            Receipt = apps.get_model('gatherings', 'Receipt')
            Receipt.objects.create(event=event, actor=teacher, request_id=uuid.uuid4(), digest='a' * 64, command={'action': 'start', 'reason': '기존 기록'}, result={'historical': True})
            Change = apps.get_model('gatherings', 'RosterChange')
            Change.objects.create(event=event, round=rd, target=target, member=member, actor=teacher, kind='set_attendance', reason='원래 귀가 확인', before={'disposition': 'expected'}, after={'disposition': 'departed'})
            models = [Member, Round, Target, State, Receipt, Change]
            before = {m.__name__: list(m.objects.order_by('pk').values()) for m in models}
            executor = MigrationExecutor(connection)
            executor.migrate(leaves)
            current = executor.loader.project_state(leaves).apps
            for model in models:
                updated = current.get_model('gatherings', model.__name__)
                after = list(updated.objects.order_by('pk').values())
                if model.__name__ == 'Membership':
                    for row in after:
                        self.assertFalse(row.pop('attendance_review_required'))
                self.assertEqual(after, before[model.__name__], model.__name__)
        finally:
            MigrationExecutor(connection).migrate(leaves)
