"""Human intake/state/receipt contracts using synthetic accounts and events."""
import copy
import hashlib
import json
import uuid
from datetime import timedelta
from unittest.mock import patch
from django.contrib.auth import get_user_model
from django.test import TestCase
from django.utils import timezone
from rest_framework.test import APIClient
from config.testing import retryable_database_error
from observations.models import Event, Source, DeviceCredential
from gatherings.models import Membership, EventState, Round, Target, Receipt
from .models import SafetyCase, SafetyAction, ParticipantSourceLink, OperationReceipt


class OperationsTests(TestCase):
    def setUp(self):
        U=get_user_model();self.owner=U.objects.create_user('ops-owner');self.teacher=U.objects.create_user('ops-teacher')
        self.student=U.objects.create_user('ops-student');self.other=U.objects.create_user('ops-other');self.stranger=U.objects.create_user('ops-stranger',is_staff=True)
        self.event=Event.objects.create(owner=self.owner,name='Synthetic operations')
        self.member=Membership.objects.create(event=self.event,user=self.student,role='student',display_name='Student A',attendance_review_required=True)
        self.other_member=Membership.objects.create(event=self.event,user=self.other,role='student',display_name='Student B')
        self.teacher_member=Membership.objects.create(event=self.event,user=self.teacher,role='teacher',display_name='Assistant')
        self.source=Source.objects.create(event=self.event,kind='development',modality='video',device_label='Synthetic stream',subject_ref='unverified-free-text')
        self.base=f'/api/operations/events/{self.event.pk}/';self.c=APIClient()

    def post(self,body,actor=None,status=200,path=None):
        self.c.force_authenticate(actor or self.owner)
        response=self.c.post(path or self.base+'commands/',copy.deepcopy(body),format='json')
        self.assertEqual(response.status_code,status,response.data);return response.data

    def get(self,path=None,actor=None,status=200):
        self.c.force_authenticate(actor or self.owner);response=self.c.get(path or self.base+'snapshot/')
        self.assertEqual(response.status_code,status,response.data);return response.data

    def cmd(self,action,actor=None,status=200,**kw):
        self.last={'action':action,'request_id':str(uuid.uuid4()),**kw}
        return self.post(self.last,actor,status)

    def sos(self,actor=None,**kw):
        return self.cmd('open_sos',actor=actor or self.student,**kw)

    def case_action(self,case,action,actor=None,status=200,**kw):
        case_id=case['id'] if isinstance(case,dict) else str(case.pk)
        revision=SafetyCase.objects.get(pk=case_id).revision
        return self.cmd(action,actor,status,case_id=case_id,expected_revision=revision,**kw)

    def resolve(self,case):
        self.case_action(case,'acknowledge',self.teacher)
        self.case_action(case,'record_action',self.teacher,action_code='checking',note='Moved to the student')
        self.case_action(case,'confirm_physical',self.teacher,verified=True,note='Teacher directly checked the student')
        return self.case_action(case,'resolve',self.teacher,verified=True,note='Direct confirmation complete',resolution_code='directly_checked')

    def lookup(self,body,actor=None,status=200):
        return self.post({'kind':'operations','command':body},actor,status,self.base+'recovery/')

    def gather(self,action,**kw):
        state=EventState.objects.filter(event=self.event).first()
        return self.post({'action':action,'request_id':str(uuid.uuid4()),'expected_revision':state.revision if state else 0,**kw},
                         path=f'/api/gather/events/{self.event.pk}/actions/')

    def gathered(self):
        r=self.gather('create',place='Synthetic gate',instruction='Meet teacher')
        for target in Target.objects.filter(round_id=r['round_id']):
            self.gather('confirm',round_id=r['round_id'],target_id=str(target.pk))
        self.gather('complete',round_id=r['round_id']);return r['round_id']

    def link(self,**kw):
        return self.cmd('link_source',source_id=str(self.source.pk),member_id=self.member.pk,verified=True,reason='Owner verified student and source',**kw)

    def test_manual_sos_without_round_device_or_ai_is_durable(self):
        self.source.enabled=False;self.source.save()
        result=self.sos();case=SafetyCase.objects.get()
        self.assertEqual(case.member_id,self.member.pk);self.assertEqual(case.stage_at_open,'preparation')
        self.assertEqual(case.state,'open');self.assertIsNone(case.originating_round_id)
        self.assertEqual(SafetyAction.objects.count(),1);self.assertEqual(OperationReceipt.objects.count(),1)
        self.assertEqual(result['case']['id'],str(case.pk));self.assertEqual(result['case_revision'],1)
        self.assertEqual(Target.objects.count(),0)
        self.member.refresh_from_db();self.assertTrue(self.member.attendance_review_required)
        from risk_reviews.models import RiskResult,AdapterRun
        self.assertEqual(RiskResult.objects.count()+AdapterRun.objects.count(),0)

    def test_inactive_owner_does_not_revoke_active_student_and_assistant(self):
        self.owner.is_active=False;self.owner.save(update_fields=['is_active'])
        case=self.sos()['case'];self.resolve(case)
        self.assertEqual(SafetyCase.objects.get().state,'resolved')

    def test_success_confirmation_matches_exact_raw_actor_event_request_kind(self):
        self.sos(message='도움이 필요해요')
        body=self.last.copy();data=self.post(body,self.student)
        c=data['confirmation'];expected=hashlib.sha256(json.dumps(body,sort_keys=True,separators=(',',':'),ensure_ascii=True).encode()).hexdigest()
        self.assertEqual(c,{'version':'workflow-confirmation-v039','actor_id':self.student.pk,'event_id':str(self.event.pk),
                           'request_id':body['request_id'],'kind':'operations','command_digest':expected})
        self.assertTrue(data['replayed'])

    def test_same_uuid_replays_one_case_and_new_uuid_keeps_second_sos(self):
        first=self.sos();body=self.last.copy();again=self.post(body,self.student)
        self.assertEqual(first['case_id'],again['case_id']);self.assertTrue(again['replayed'])
        self.assertEqual((SafetyCase.objects.count(),SafetyAction.objects.count(),OperationReceipt.objects.count()),(1,1,1))
        second=self.sos();self.assertNotEqual(second['case_id'],first['case_id']);self.assertEqual(SafetyCase.objects.count(),2)

    def test_old_receipt_returns_current_case_without_repeating_state_effects(self):
        case=self.sos()['case'];body=self.last.copy();original=OperationReceipt.objects.get().result.copy()
        self.resolve(case);replayed=self.post(body,self.student)
        self.assertTrue(replayed['replayed']);self.assertEqual(replayed['case']['state'],'resolved')
        self.assertEqual(OperationReceipt.objects.get(request_id=body['request_id']).result,original)
        self.assertEqual(replayed['case_revision'],1)

    def test_request_uuid_changed_body_or_action_is_conflict(self):
        self.sos(message='Original');body=self.last.copy()
        self.assertEqual(self.post({**body,'message':'Changed'},self.student,409)['code'],'request_reused')
        self.assertEqual(SafetyCase.objects.count(),1)

    def test_student_display_and_response_never_confirm_or_resolve(self):
        case=self.cmd('open_call',member_id=self.member.pk,message='Come to the gate')['case']
        self.case_action(case,'display_reported',self.student)
        response=self.case_action(case,'respond',self.student,response='coming')
        self.assertEqual(response['case']['state'],'open');self.assertIsNone(response['case']['physical_confirmed_at'])
        self.case_action(case,'resolve',self.student,status=404,verified=True,note='Student says fine',resolution_code='directly_checked')

    def test_teacher_must_ack_act_confirm_before_resolve(self):
        case=self.sos()['case']
        self.case_action(case,'record_action',status=409,action_code='checking',note='Too early')
        self.case_action(case,'confirm_physical',status=409,verified=True,note='Too early')
        self.case_action(case,'resolve',status=409,verified=True,note='Too early',resolution_code='directly_checked')
        self.case_action(case,'acknowledge')
        self.case_action(case,'resolve',status=409,verified=True,note='Still early',resolution_code='directly_checked')
        self.case_action(case,'record_action',action_code='assisting',note='Helping')
        self.case_action(case,'resolve',status=409,verified=True,note='Not directly checked',resolution_code='directly_checked')
        self.case_action(case,'confirm_physical',verified=True,note='Direct teacher observation')
        self.case_action(case,'resolve',verified=True,note='Done',resolution_code='directly_checked')
        self.assertEqual(list(SafetyAction.objects.values_list('action',flat=True)),['open_sos','acknowledge','record_action','confirm_physical','resolve'])

    def test_exception_resolution_need_help_and_unverified_confirmation_rejected(self):
        case=self.sos()['case']
        self.case_action(case,'respond',self.student,status=400,response='need_help')
        self.case_action(case,'resolve',status=400,verified=True,note='Handoff',resolution_code='assistance_handoff')
        self.case_action(case,'confirm_physical',status=400,verified=1,note='Not a boolean')
        self.assertEqual(SafetyAction.objects.count(),1)

    def test_student_can_only_see_and_respond_to_own_case(self):
        own=self.sos()['case'];other=self.sos(self.other)['case']
        snapshot=self.get(actor=self.student)
        self.assertEqual([c['id'] for c in snapshot['cases']],[own['id']]);self.assertEqual(snapshot['members'],[])
        self.get(self.base+'cases/'+other['id']+'/',self.student,404)
        self.case_action(other,'respond',self.student,status=404,response='seen')
        self.assertEqual(snapshot['sources'],[])

    def test_teacher_member_can_handle_cases_but_cannot_bind_device(self):
        case=self.sos()['case'];self.case_action(case,'acknowledge',self.teacher)
        self.cmd('open_call',actor=self.teacher,member_id=self.member.pk,message='Meet me')
        self.link(actor=self.teacher,status=404)
        self.assertEqual(self.get(actor=self.teacher)['sources'],[])

    def test_wrong_event_staff_and_inactive_student_denied(self):
        self.sos(actor=self.stranger,status=404)
        self.get(actor=self.stranger,status=404)
        self.student.is_active=False;self.student.save()
        self.sos(status=404)
        self.assertEqual(SafetyCase.objects.count(),0)

    def test_role_revocation_blocks_receipt_replay_and_lookup_before_old_commit(self):
        self.sos();body=self.last.copy();self.member.active=False;self.member.save(update_fields=['active'])
        self.post(body,self.student,404);self.lookup(body,self.student,404)
        self.assertEqual(SafetyCase.objects.count(),1)

    def test_revoked_assistant_cannot_replay_teacher_action(self):
        case=self.sos()['case'];self.case_action(case,'acknowledge',self.teacher);body=self.last.copy()
        self.teacher_member.active=False;self.teacher_member.save(update_fields=['active'])
        self.post(body,self.teacher,404);self.lookup(body,self.teacher,404)

    def test_source_attribution_never_reassigns_even_after_retirement(self):
        linked=self.link();link=linked['link'];source_before=Source.objects.values().get(pk=self.source.pk)
        self.cmd('retire_source_link',link_id=link['id'],expected_link_revision=1,reason='Retired with evidence')
        self.cmd('link_source',status=409,source_id=str(self.source.pk),member_id=self.other_member.pk,verified=True,reason='Must use a new source')
        self.assertEqual(ParticipantSourceLink.objects.get().member_id,self.member.pk)
        self.assertEqual(Source.objects.values().get(pk=self.source.pk),source_before)

    def test_multiple_streams_for_one_student_and_other_event_guard(self):
        self.link();source=Source.objects.create(event=self.event,kind='smartphone',modality='location',device_label='Second stream')
        self.cmd('link_source',source_id=str(source.pk),member_id=self.member.pk,verified=True,reason='Second modality')
        other_event=Event.objects.create(owner=self.owner,name='Other')
        other_source=Source.objects.create(event=other_event,kind='development',modality='video',device_label='Other event')
        self.cmd('link_source',status=404,source_id=str(other_source.pk),member_id=self.member.pk,verified=True,reason='Wrong event')
        self.assertEqual(ParticipantSourceLink.objects.count(),2)

    def test_retire_does_not_revoke_tokens_or_disable_source(self):
        token=DeviceCredential.objects.create(source=self.source,issuer=self.owner,request_id=uuid.uuid4(),request_digest='0'*64,
             secret_digest='1'*64,label='Synthetic',expires_at=timezone.now()+timedelta(hours=1))
        before=DeviceCredential.objects.values().get(pk=token.pk);linked=self.link()['link']
        result=self.cmd('retire_source_link',link_id=linked['id'],expected_link_revision=1,reason='Keep token operation separate')
        self.assertIsNotNone(result['link']['ended_at']);self.assertFalse(result['link']['active'])
        self.assertEqual(DeviceCredential.objects.values().get(pk=token.pk),before)
        self.source.refresh_from_db();self.assertTrue(self.source.enabled)

    def test_link_replay_after_student_revocation_does_not_reactivate_membership(self):
        self.link();body=self.last.copy();self.member.active=False;self.member.save(update_fields=['active'])
        replay=self.post(body);self.assertTrue(replay['replayed']);self.assertFalse(replay['link']['active'])
        self.member.refresh_from_db();self.assertFalse(self.member.active)

    def test_sos_gates_start_and_end_but_allows_new_gathering(self):
        case=self.sos()['case'];self.gathered()
        state=EventState.objects.get(event=self.event)
        blocked={'action':'start','request_id':str(uuid.uuid4()),'expected_revision':state.revision,'preparation_confirmed':True}
        self.assertEqual(self.post(blocked,status=409,path=f'/api/gather/events/{self.event.pk}/actions/')['code'],'unresolved_operations')
        self.resolve(case);self.gather('start',preparation_confirmed=True)
        again=self.sos()['case'];state.refresh_from_db()
        body={'action':'end_event','request_id':str(uuid.uuid4()),'expected_revision':state.revision,'verified':True}
        self.assertEqual(self.post(body,status=409,path=f'/api/gather/events/{self.event.pk}/actions/')['code'],'unresolved_operations')
        self.resolve(again);self.gather('end_event',verified=True)

    def test_closed_sos_and_followup_preserve_original_end_snapshot(self):
        rid=self.gathered();self.gather('start',preparation_confirmed=True);self.gather('end_event',verified=True)
        original=copy.deepcopy(EventState.objects.get(event=self.event).closure_snapshot)
        round_original=copy.deepcopy(Round.objects.get(pk=rid).completion_snapshot)
        case=self.sos()['case'];self.assertEqual(case['stage_at_open'],'closed_late')
        self.resolve(case)
        response=self.case_action(case,'respond',self.student,response='seen')['case']
        self.assertEqual(response['state'],'resolved');self.assertTrue(response['response_after_event_end']);self.assertTrue(response['response_after_case_resolution'])
        self.assertEqual(EventState.objects.get(event=self.event).closure_snapshot,original)
        self.assertEqual(Round.objects.get(pk=rid).completion_snapshot,round_original)
        self.cmd('open_call',status=409,member_id=self.member.pk,message='No new calls after end')
        self.link(status=409)

    def test_late_response_strict_revision_does_not_undo_teacher_resolution(self):
        case=self.cmd('open_call',member_id=self.member.pk,message='Please come')['case']
        old={'action':'respond','request_id':str(uuid.uuid4()),'case_id':case['id'],'expected_revision':1,'response':'coming'}
        self.resolve(case);self.post(old,self.student,409)
        before=SafetyCase.objects.get(pk=case['id']).resolved_at
        self.case_action(case,'respond',self.student,response='coming')
        current=SafetyCase.objects.get(pk=case['id']);self.assertEqual(current.resolved_at,before);self.assertEqual(current.state,'resolved')

    def test_recovery_committed_not_recorded_and_past_revision_are_distinct(self):
        created=self.sos();body=self.last.copy();before=OperationReceipt.objects.count()
        result=self.lookup(body,self.student);self.assertEqual(result['state'],'committed');self.assertIsNone(result['ordering'])
        case=created['case'];unknown={'action':'acknowledge','request_id':str(uuid.uuid4()),'case_id':case['id'],'expected_revision':1}
        same=self.lookup(unknown);self.assertEqual(same['ordering']['reason'],'same_revision_unknown');self.assertTrue(same['ordering']['blocked_for_new_command'])
        self.case_action(case,'acknowledge');current=self.lookup(unknown)
        self.assertEqual(current['state'],'not_recorded');self.assertEqual(current['ordering']['reason'],'past_revision')
        self.assertFalse(current['ordering']['blocked_for_new_command']);self.post(unknown,status=409)
        self.assertEqual(OperationReceipt.objects.count(),before+1)

    def test_recovery_ahead_and_committed_case_ordering(self):
        case=self.sos()['case'];future={'action':'respond','request_id':str(uuid.uuid4()),'case_id':case['id'],'expected_revision':50,'response':'seen'}
        self.assertEqual(self.lookup(future,self.student)['ordering']['reason'],'revision_ahead')
        self.case_action(case,'respond',self.student,response='seen');body=self.last.copy()
        self.case_action(case,'acknowledge')
        result=self.lookup(body,self.student);self.assertEqual(result['ordering']['reason'],'committed');self.assertFalse(result['ordering']['blocked_for_new_command'])

    def test_readonly_recovery_does_not_create_event_state_or_receipt(self):
        self.assertFalse(EventState.objects.filter(event=self.event).exists())
        body={'action':'open_sos','request_id':str(uuid.uuid4())}
        result=self.lookup(body,self.student);self.assertEqual(result['state'],'not_recorded')
        self.assertFalse(EventState.objects.filter(event=self.event).exists());self.assertEqual(OperationReceipt.objects.count(),0)

    def test_failed_action_or_receipt_rolls_back_new_case_and_event_revision(self):
        for path in ('operations.services.SafetyAction.objects.create','operations.services.OperationReceipt.objects.create'):
            with self.subTest(path=path),patch(path,side_effect=retryable_database_error()):self.sos(status=503)
            self.assertEqual(SafetyCase.objects.count(),0);self.assertEqual(SafetyAction.objects.count(),0)
            self.assertFalse(EventState.objects.filter(event=self.event).exists())

    def test_failed_followup_receipt_preserves_previous_case_and_audit(self):
        case=self.sos()['case'];before=SafetyCase.objects.values().get(pk=case['id']);old_audit=list(SafetyAction.objects.values())
        with patch('operations.services.OperationReceipt.objects.create',side_effect=retryable_database_error()):
            self.case_action(case,'acknowledge',status=503)
        self.assertEqual(SafetyCase.objects.values().get(pk=case['id']),before);self.assertEqual(list(SafetyAction.objects.values()),old_audit)

    def test_cases_and_action_history_paginate_without_hiding_unresolved_total(self):
        for _ in range(53):self.sos()
        first=self.get(self.base+'cases/',self.student);self.assertEqual(len(first['results']),50);self.assertEqual(first['unresolved_count'],53)
        second=self.get(self.base+'cases/?before='+str(first['next_cursor']),self.student)
        self.assertEqual(len(second['results']),3);self.assertFalse(second['has_more'])
        self.assertFalse({x['id'] for x in first['results']} & {x['id'] for x in second['results']})
        self.assertTrue(self.get(actor=self.student)['cases_has_more'])
        case=first['results'][0]
        for _ in range(52):self.case_action(case,'display_reported',self.student)
        detail=self.get(self.base+'cases/'+case['id']+'/',self.student)
        self.assertEqual(len(detail['actions']),50);self.assertTrue(detail['has_more'])
        last=self.get(self.base+'cases/'+case['id']+'/?before='+str(detail['next_cursor']),self.student)
        self.assertEqual(len(last['actions']),3)

    def test_strict_fields_limits_and_current_actor_header(self):
        self.sos(status=400,source_id=str(self.source.pk))
        self.sos(status=400,expected_revision=1)
        self.sos(status=400,message='x'*501)
        case=self.sos()['case']
        self.case_action(case,'respond',self.student,status=400,response=['seen'])
        self.cmd('open_call',status=400,member_id=True,message='Wrong integer type')
        self.c.force_authenticate(self.student)
        response=self.c.post(self.base+'commands/',{'action':'open_sos','request_id':str(uuid.uuid4())},format='json',HTTP_X_WORKFLOW_ACTOR=str(self.other.pk))
        self.assertEqual(response.status_code,403)

    def test_duplicate_json_keys_and_body_limit_rejected_without_case(self):
        self.c.force_authenticate(self.student);rid=str(uuid.uuid4())
        response=self.c.post(self.base+'commands/',f'{{"action":"open_sos","request_id":"{rid}","request_id":"{rid}"}}',content_type='application/json')
        self.assertEqual(response.status_code,400)
        response=self.c.post(self.base+'commands/','x'*32769,content_type='application/json')
        self.assertEqual(response.status_code,400);self.assertEqual(SafetyCase.objects.count(),0)

    def test_anonymous_and_device_bearer_cannot_impersonate_student(self):
        self.c.force_authenticate(None)
        response=self.c.post(self.base+'commands/',{'action':'open_sos','request_id':str(uuid.uuid4())},format='json',HTTP_AUTHORIZATION='Device sd1.synthetic')
        self.assertEqual(response.status_code,403);self.assertEqual(SafetyCase.objects.count(),0)

    def test_no_store_and_event_list_own_visibility(self):
        self.sos();events=self.get('/api/operations/events/',self.student)
        self.assertEqual(events['results'][0]['unresolved_count'],1)
        self.c.force_authenticate(self.student);self.assertIn('no-store',self.c.get(self.base+'snapshot/')['Cache-Control'])
        self.assertEqual(self.get('/api/operations/events/',self.stranger)['results'],[])
