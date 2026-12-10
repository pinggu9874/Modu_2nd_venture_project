import django.db.models.deletion
import django.utils.timezone
import uuid
from django.conf import settings
from django.db import migrations, models


class Migration(migrations.Migration):

    initial = True

    dependencies = [
        ('gatherings', '0006_membership_attendance_review_required'),
        ('observations', '0004_reconciliationreceipt'),
        migrations.swappable_dependency(settings.AUTH_USER_MODEL),
    ]

    operations = [
        migrations.CreateModel(
            name='ParticipantSourceLink',
            fields=[
                ('id', models.UUIDField(default=uuid.uuid4, editable=False, primary_key=True, serialize=False)),
                ('created_at', models.DateTimeField(default=django.utils.timezone.now, editable=False)),
                ('verified_at', models.DateTimeField()),
                ('reason', models.CharField(max_length=300)),
                ('revision', models.PositiveIntegerField(default=1)),
                ('ended_at', models.DateTimeField(null=True)),
                ('end_reason', models.CharField(blank=True, max_length=300)),
                ('created_by', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, related_name='+', to=settings.AUTH_USER_MODEL)),
                ('ended_by', models.ForeignKey(null=True, on_delete=django.db.models.deletion.PROTECT, related_name='+', to=settings.AUTH_USER_MODEL)),
                ('member', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, to='gatherings.membership')),
                ('source', models.OneToOneField(on_delete=django.db.models.deletion.PROTECT, related_name='participant_link', to='observations.source')),
            ],
        ),
        migrations.CreateModel(
            name='SafetyCase',
            fields=[
                ('id', models.UUIDField(default=uuid.uuid4, editable=False, primary_key=True, serialize=False)),
                ('sequence', models.PositiveBigIntegerField()),
                ('origin', models.CharField(max_length=16)),
                ('received_at', models.DateTimeField(default=django.utils.timezone.now, editable=False)),
                ('stage_at_open', models.CharField(max_length=16)),
                ('state', models.CharField(default='open', max_length=24)),
                ('revision', models.PositiveIntegerField(default=1)),
                ('message', models.CharField(blank=True, max_length=500)),
                ('display_reported_at', models.DateTimeField(null=True)),
                ('student_response_at', models.DateTimeField(null=True)),
                ('student_response', models.CharField(blank=True, max_length=12)),
                ('response_after_event_end', models.BooleanField(default=False)),
                ('response_after_case_resolution', models.BooleanField(default=False)),
                ('teacher_ack_at', models.DateTimeField(null=True)),
                ('latest_action_at', models.DateTimeField(null=True)),
                ('physical_confirmed_at', models.DateTimeField(null=True)),
                ('resolved_at', models.DateTimeField(null=True)),
                ('resolution_code', models.CharField(blank=True, max_length=32)),
                ('resolution_note', models.CharField(blank=True, max_length=1000)),
                ('event', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, related_name='safety_cases', to='observations.event')),
                ('member', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, to='gatherings.membership')),
                ('opened_by', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, related_name='+', to=settings.AUTH_USER_MODEL)),
                ('originating_round', models.ForeignKey(null=True, on_delete=django.db.models.deletion.PROTECT, to='gatherings.round')),
                ('physical_confirmed_by', models.ForeignKey(null=True, on_delete=django.db.models.deletion.PROTECT, related_name='+', to=settings.AUTH_USER_MODEL)),
                ('resolved_by', models.ForeignKey(null=True, on_delete=django.db.models.deletion.PROTECT, related_name='+', to=settings.AUTH_USER_MODEL)),
                ('teacher_ack_by', models.ForeignKey(null=True, on_delete=django.db.models.deletion.PROTECT, related_name='+', to=settings.AUTH_USER_MODEL)),
            ],
        ),
        migrations.CreateModel(
            name='SafetyAction',
            fields=[
                ('id', models.BigAutoField(auto_created=True, primary_key=True, serialize=False, verbose_name='ID')),
                ('action', models.CharField(max_length=32)),
                ('case_revision', models.PositiveIntegerField()),
                ('created_at', models.DateTimeField(default=django.utils.timezone.now, editable=False)),
                ('note', models.CharField(blank=True, max_length=1000)),
                ('response', models.CharField(blank=True, max_length=12)),
                ('action_code', models.CharField(blank=True, max_length=24)),
                ('after_event_end', models.BooleanField(default=False)),
                ('after_case_resolution', models.BooleanField(default=False)),
                ('before', models.JSONField()),
                ('after', models.JSONField()),
                ('actor', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, to=settings.AUTH_USER_MODEL)),
                ('case', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, related_name='actions', to='operations.safetycase')),
            ],
        ),
        migrations.CreateModel(
            name='OperationReceipt',
            fields=[
                ('id', models.BigAutoField(auto_created=True, primary_key=True, serialize=False, verbose_name='ID')),
                ('request_id', models.UUIDField()),
                ('request_digest', models.CharField(max_length=64)),
                ('command', models.JSONField()),
                ('result', models.JSONField()),
                ('committed_at', models.DateTimeField(default=django.utils.timezone.now, editable=False)),
                ('actor', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, to=settings.AUTH_USER_MODEL)),
                ('event', models.ForeignKey(on_delete=django.db.models.deletion.PROTECT, to='observations.event')),
                ('link', models.ForeignKey(null=True, on_delete=django.db.models.deletion.PROTECT, to='operations.participantsourcelink')),
                ('case', models.ForeignKey(null=True, on_delete=django.db.models.deletion.PROTECT, to='operations.safetycase')),
            ],
        ),
        migrations.AddIndex(
            model_name='participantsourcelink',
            index=models.Index(fields=['member', 'ended_at'], name='operation_link_member'),
        ),
        migrations.AddConstraint(
            model_name='participantsourcelink',
            constraint=models.CheckConstraint(condition=models.Q(('revision__gte', 1)), name='operation_link_revision'),
        ),
        migrations.AddConstraint(
            model_name='participantsourcelink',
            constraint=models.CheckConstraint(condition=models.Q(models.Q(('ended_at__isnull', True), ('ended_by__isnull', True)), models.Q(('ended_at__isnull', False), ('ended_by__isnull', False)), _connector='OR'), name='operation_link_ended_pair'),
        ),
        migrations.AddIndex(
            model_name='safetycase',
            index=models.Index(fields=['event', 'state', '-sequence'], name='operation_case_open'),
        ),
        migrations.AddIndex(
            model_name='safetycase',
            index=models.Index(fields=['member', '-sequence'], name='operation_case_member'),
        ),
        migrations.AddConstraint(
            model_name='safetycase',
            constraint=models.UniqueConstraint(fields=('event', 'sequence'), name='operation_case_sequence'),
        ),
        migrations.AddConstraint(
            model_name='safetycase',
            constraint=models.CheckConstraint(condition=models.Q(('revision__gte', 1), ('sequence__gte', 1)), name='operation_case_revision'),
        ),
        migrations.AddConstraint(
            model_name='safetycase',
            constraint=models.CheckConstraint(condition=models.Q(('origin__in', ['student_sos', 'teacher_call'])), name='operation_case_origin'),
        ),
        migrations.AddConstraint(
            model_name='safetycase',
            constraint=models.CheckConstraint(condition=models.Q(('stage_at_open__in', ['preparation', 'activity', 'closed_late'])), name='operation_case_stage'),
        ),
        migrations.AddConstraint(
            model_name='safetycase',
            constraint=models.CheckConstraint(condition=models.Q(('state__in', ['open', 'acknowledged', 'acting', 'physically_confirmed', 'resolved'])), name='operation_case_state'),
        ),
        migrations.AddConstraint(
            model_name='safetycase',
            constraint=models.CheckConstraint(condition=models.Q(('student_response__in', ['', 'seen', 'coming'])), name='operation_case_response'),
        ),
        migrations.AddConstraint(
            model_name='safetycase',
            constraint=models.CheckConstraint(condition=models.Q(models.Q(('physical_confirmed_at__isnull', False), ('resolution_code', 'directly_checked'), ('resolved_at__isnull', False), ('resolved_by__isnull', False), ('state', 'resolved')), models.Q(models.Q(('state', 'resolved'), _negated=True), ('resolution_code', ''), ('resolved_at__isnull', True), ('resolved_by__isnull', True)), _connector='OR'), name='operation_case_resolution'),
        ),
        migrations.AddConstraint(
            model_name='safetycase',
            constraint=models.CheckConstraint(condition=models.Q(models.Q(('physical_confirmed_at__isnull', True), ('physical_confirmed_by__isnull', True)), models.Q(('physical_confirmed_at__isnull', False), ('physical_confirmed_by__isnull', False)), _connector='OR'), name='operation_physical_pair'),
        ),
        migrations.AddIndex(
            model_name='safetyaction',
            index=models.Index(fields=['actor', 'created_at'], name='operation_action_actor'),
        ),
        migrations.AddConstraint(
            model_name='safetyaction',
            constraint=models.UniqueConstraint(fields=('case', 'case_revision'), name='operation_action_revision'),
        ),
        migrations.AddIndex(
            model_name='operationreceipt',
            index=models.Index(fields=['event', 'committed_at', 'id'], name='operation_receipt_event'),
        ),
        migrations.AddConstraint(
            model_name='operationreceipt',
            constraint=models.UniqueConstraint(fields=('actor', 'request_id'), name='operation_actor_request'),
        ),
    ]
