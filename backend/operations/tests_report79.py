import uuid
from django.test import TestCase,TransactionTestCase
from django.utils import timezone
from gatherings.models import Round, Target, EventState
from .models import SafetyCase, SafetyAction
from . import tests as fixtures
from .report_details79 import details

class UnifiedReport79Tests(TestCase):
    setUp=fixtures.OperationsTests.setUp
    def report(self):
        EventState.objects.update_or_create(event=self.event,defaults={'ended_at':timezone.now()})
        self.c.force_authenticate(self.owner)
        return self.c.get(self.base+'report/')
    def make_round(self,number=1):
        return Round.objects.create(event=self.event,number=number,instruction='합성 집합',place='합성 장소',status='completed',created_by=self.owner,closed_at=timezone.now())
    def make_case(self,origin='student_sos',message='합성 요청'):
        return SafetyCase.objects.create(event=self.event,member=self.member,sequence=SafetyCase.objects.count()+1,origin=origin,opened_by=self.student,stage_at_open='preparation',message=message)
    def test_response_rate_denominator_excludes_departed_but_preserves_rows(self):
        r=self.make_round();Target.objects.create(round=r,member=self.member,display_name='합성 A',acknowledged_at=timezone.now())
        Target.objects.create(round=r,member=self.other_member,display_name='합성 B',disposition='departed')
        d=details(self.event)['round_details'][0]
        self.assertEqual((d['total'],d['eligible'],d['responded'],d['missing'],d['response_rate']),(2,1,1,0,100.0))
        self.assertEqual(len(d['targets']),2)
    def test_zero_denominator_is_not_fabricated_full_response(self):
        self.make_round();d=details(self.event)['round_details'][0];self.assertIsNone(d['response_rate'])
        self.assertEqual(d['missing'],0)
    def test_direct_check_is_not_student_response(self):
        r=self.make_round();Target.objects.create(round=r,member=self.member,display_name='합성 A',confirmed_at=timezone.now(),confirmed_by=self.teacher)
        d=details(self.event)['round_details'][0];self.assertEqual((d['missing'],d['responded']),(1,0))
        self.assertIsNotNone(d['targets'][0]['confirmed'])
    def test_call_and_sos_are_both_present(self):
        self.make_case();self.make_case('teacher_call');d=details(self.event)
        self.assertEqual({x['origin'] for x in d['case_details']},{'학생 SOS','교사 호출'})
        self.assertEqual(d['unresolved_count'],2)
    def test_notes_escape_and_all_late_actions_remain(self):
        c=self.make_case(message='<script>bad()</script>')
        for i in range(105):SafetyAction.objects.create(case=c,actor=self.teacher,action='record_action',case_revision=i+1,note='합성 메모 <b> '+str(i),before={},after={},after_event_end=True)
        d=details(self.event);self.assertEqual(len(d['case_details'][0]['steps']),105)
        response=self.report();self.assertContains(response,'합성 메모 &lt;b&gt; 104');self.assertNotContains(response,'<script>bad()')
        self.assertContains(response,'행사 종료 뒤 기록');self.assertContains(response,'&lt;script&gt;bad()')
    def test_scope_excludes_other_event_and_does_not_mutate_actions(self):
        self.make_case();before=(SafetyCase.objects.count(),SafetyAction.objects.count())
        self.report();self.assertEqual(before,(SafetyCase.objects.count(),SafetyAction.objects.count()))
        self.c.force_authenticate(self.stranger);self.assertEqual(self.c.get(self.base+'report/').status_code,404)
    def test_removed_marker_and_exact_time_are_visible(self):
        c=self.make_case();c.opened_while_removed=True;c.roster_removed_at=timezone.now();c.save()
        response=self.report();self.assertContains(response,'명단 해제됨');self.assertContains(response,'기준 시각')
    def test_each_round_uses_frozen_target_names(self):
        r=self.make_round();Target.objects.create(round=r,member=self.member,display_name='당시 합성 이름')
        self.member.display_name='변경된 이름';self.member.save()
        self.assertEqual(details(self.event)['round_details'][0]['targets'][0]['name'],'당시 합성 이름')

class ReportSnapshot79Tests(TransactionTestCase):
    def test_read_only_repeatable_snapshot_used_outside_testcase_transaction(self):
        from django.db import connection
        from .report_details79 import consistent_read
        @consistent_read
        def probe():
            with connection.cursor() as c:
                c.execute('SHOW transaction_isolation');level=c.fetchone()[0]
                c.execute('SHOW transaction_read_only');readonly=c.fetchone()[0]
            return level,readonly
        self.assertEqual(probe(),('repeatable read','on'))
        self.assertFalse(connection.in_atomic_block)
