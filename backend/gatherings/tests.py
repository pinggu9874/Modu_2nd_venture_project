from config.testing import retryable_database_error
import uuid
from unittest.mock import patch
from django.contrib.auth import get_user_model
from django.db import IntegrityError, OperationalError, transaction
from django.test import TestCase
from rest_framework.test import APIClient
from observations.models import Event
from .models import Membership, Round, Target, Receipt, EventState


class GatheringTests(TestCase):
    def setUp(self):
        U=get_user_model()
        self.t=U.objects.create_user('teacher'); self.s=U.objects.create_user('student'); self.s2=U.objects.create_user('student2')
        self.other=U.objects.create_user('outsider',is_staff=True); self.assistant=U.objects.create_user('assistant')
        self.e=Event.objects.create(owner=self.t,name='Synthetic trip')
        self.m=Membership.objects.create(event=self.e,user=self.s,role='student',display_name='Student A')
        self.m2=Membership.objects.create(event=self.e,user=self.s2,role='student',display_name='Student B')
        self.a=Membership.objects.create(event=self.e,user=self.assistant,role='teacher',display_name='Assistant')
        self.c=APIClient(); self.c.force_authenticate(self.t); self.base=f'/api/gather/events/{self.e.pk}/'
    def rev(self):
        s=EventState.objects.filter(event=self.e).first();return s.revision if s else 0
    def post(self,action,actor=None,status=200,**kw):
        self.c.force_authenticate(actor or self.t)
        d={'action':action,'request_id':str(uuid.uuid4()),'expected_revision':self.rev(),**kw}
        r=self.c.post(self.base+'actions/',d,format='json');self.assertEqual(r.status_code,status,r.data);return r
    def create(self):
        r=self.post('create',place='Gate',instruction='Meet at the gate');return r.data['round_id']
    def confirm_all(self,r):
        for t in Target.objects.filter(round_id=r): self.post('confirm',round_id=r,target_id=str(t.pk))
    def state(self,user):
        self.c.force_authenticate(user);return self.c.get(self.base)
    def test_anonymous_denied(self):
        self.c.force_authenticate(None);self.assertEqual(self.c.get(self.base).status_code,403)
    def test_staff_outsider_not_teacher(self):
        self.assertEqual(self.state(self.other).status_code,404)
        self.post('create',actor=self.other,place='x',instruction='y',status=404)
    def test_student_only_sees_self(self):
        self.create();d=self.state(self.s).data;self.assertEqual(len(d['round']['targets']),1)
        self.assertNotIn('Student B',str(d));self.assertNotIn('confirmed_by',d['round']['targets'][0]);self.assertNotIn('can_complete',d['round'])
    def test_student_cannot_complete_or_confirm(self):
        r=self.create();t=Target.objects.first()
        self.post('confirm',actor=self.s,round_id=r,target_id=str(t.pk),status=404)
        self.post('complete',actor=self.s,round_id=r,status=404)
    def test_student_cannot_spoof_target_or_actor(self):
        r=self.create();self.post('ack',actor=self.s,round_id=r,target_id=str(Target.objects.first().pk),status=400)
        self.post('ack',actor=self.s,round_id=r,actor_id=self.t.pk,status=400)
    def test_teacher_cannot_ack_for_student(self):
        self.post('ack',round_id=self.create(),status=404)
    def test_ack_is_not_attendance(self):
        r=self.create();self.post('ack',actor=self.s,round_id=r);t=Target.objects.get(member=self.m)
        self.assertIsNotNone(t.acknowledged_at);self.assertIsNone(t.confirmed_at)
        self.post('complete',round_id=r,status=409)
    def test_duplicate_id_replays_one_receipt(self):
        r=self.create();key=str(uuid.uuid4());rev=self.rev()
        a=self.post('ack',actor=self.s,round_id=r,request_id=key,expected_revision=rev)
        b=self.post('ack',actor=self.s,round_id=r,request_id=key,expected_revision=rev)
        self.assertTrue(b.data['replayed']);self.assertEqual(a.data['revision'],b.data['revision'])
        self.assertEqual(Receipt.objects.filter(actor=self.s).count(),1)
    def test_same_key_different_body_rejected(self):
        r=self.create();key=str(uuid.uuid4());rev=self.rev();self.post('ack',actor=self.s,round_id=r,request_id=key)
        self.post('help',actor=self.s,round_id=r,request_id=key,expected_revision=rev,status=409)
    def test_semantic_duplicate_new_id_does_not_recount(self):
        r=self.create();self.post('ack',actor=self.s,round_id=r);v=self.rev()
        self.post('ack',actor=self.s,round_id=r,status=409);self.assertEqual(self.rev(),v)
    def test_stale_revision_does_not_write(self):
        r=self.create();self.post('help',actor=self.s,round_id=r,expected_revision=0,status=409)
        self.assertFalse(Target.objects.get(member=self.m).help_open)
    def test_help_survives_ack_confirm_complete(self):
        r=self.create();self.post('help',actor=self.s,round_id=r);self.post('ack',actor=self.s,round_id=r)
        self.confirm_all(r);self.post('complete',round_id=r)
        self.assertTrue(Target.objects.get(member=self.m).help_open)
        self.post('start',preparation_confirmed=True,status=409)
        self.post('create',place='Other',instruction='Meet',status=409)
        self.post('resolve_help',round_id=r,target_id=str(Target.objects.get(member=self.m).pk),reason='Teacher spoke directly')
        self.post('start',preparation_confirmed=True)
    def test_complete_does_not_start(self):
        r=self.create();self.confirm_all(r);self.post('complete',round_id=r)
        self.assertIsNone(EventState.objects.get(event=self.e).activity_started_at)
    def test_start_needs_completed_round_and_attestation(self):
        self.post('start',preparation_confirmed=True,status=409)
        r=self.create();self.confirm_all(r);self.post('complete',round_id=r)
        self.post('start',preparation_confirmed=False,status=400);self.post('start',preparation_confirmed=True)
        self.post('start',preparation_confirmed=True,status=409)
    def test_undo_requires_reason_and_preserves_audit(self):
        r=self.create();t=Target.objects.first();self.post('confirm',round_id=r,target_id=str(t.pk))
        self.post('undo',round_id=r,target_id=str(t.pk),reason=' ',status=400)
        self.post('undo',round_id=r,target_id=str(t.pk),reason='Wrong student')
        t.refresh_from_db();self.assertIsNone(t.confirmed_at)
        old=Receipt.objects.last().command['before'];self.assertIsNotNone(old['confirmed_at']);self.assertEqual(old['confirmed_by'],self.t.pk)
    def test_completed_round_immutable(self):
        r=self.create();self.confirm_all(r);self.post('complete',round_id=r)
        self.post('undo',round_id=r,target_id=str(Target.objects.first().pk),reason='wrong',status=409)
        self.post('ack',actor=self.s,round_id=r,status=409)
    def test_new_round_clears_responses(self):
        r=self.create();self.post('ack',actor=self.s,round_id=r);self.confirm_all(r);self.post('complete',round_id=r)
        new=self.create();self.assertNotEqual(r,new);self.assertEqual(Round.objects.get(pk=new).number,2)
        self.assertFalse(Target.objects.filter(round_id=new,acknowledged_at__isnull=False).exists())
        self.assertFalse(Target.objects.filter(round_id=new,confirmed_at__isnull=False).exists())
        self.post('help',actor=self.s,round_id=r,status=409)
    def test_receipt_replay_after_new_round_does_not_change_current(self):
        r=self.create();key=str(uuid.uuid4());rev=self.rev();self.post('ack',actor=self.s,round_id=r,request_id=key)
        self.confirm_all(r);self.post('complete',round_id=r);new=self.create();v=self.rev()
        self.post('ack',actor=self.s,round_id=r,request_id=key,expected_revision=rev)
        self.assertEqual(self.rev(),v);self.assertFalse(Target.objects.filter(round_id=new,acknowledged_at__isnull=False).exists())
    def test_revoked_membership_denies_even_receipt_replay(self):
        r=self.create();key=str(uuid.uuid4());rev=self.rev();self.post('ack',actor=self.s,round_id=r,request_id=key)
        self.m.active=False;self.m.save();self.assertEqual(self.state(self.s).status_code,404)
        self.post('ack',actor=self.s,round_id=r,request_id=key,expected_revision=rev,status=404)
    def test_assistant_grant_and_revocation(self):
        r=self.create();self.post('confirm',actor=self.assistant,round_id=r,target_id=str(Target.objects.first().pk))
        self.a.active=False;self.a.save();self.post('complete',actor=self.assistant,round_id=r,status=404)
    def test_inactive_account_denied(self):
        r=self.create();self.s.is_active=False;self.s.save();self.post('ack',actor=self.s,round_id=r,status=404)
    def test_wrong_event_target_denied(self):
        r=self.create();other=Event.objects.create(owner=self.t,name='Other');old=self.base;self.base=f'/api/gather/events/{other.pk}/'
        self.post('complete',round_id=r,expected_revision=0,status=409);self.base=old
    def test_frozen_targets_and_late_member(self):
        r=self.create();u=get_user_model().objects.create_user('late');Membership.objects.create(event=self.e,user=u,role='student',display_name='Late')
        self.assertEqual(Target.objects.filter(round_id=r).count(),2);self.assertIsNone(self.state(u).data['round'])
        self.post('ack',actor=u,round_id=r,status=404)
    def test_removed_student_not_silently_excluded(self):
        r=self.create();self.m.active=False;self.m.save();self.assertEqual(Target.objects.filter(round_id=r).count(),2)
        self.post('complete',round_id=r,status=409)
    def test_roster_empty_rejected(self):
        Membership.objects.filter(role='student').update(active=False)
        self.post('create',place='x',instruction='y',status=409);self.assertEqual(Round.objects.count(),0)
    def test_roster_limit_rejected(self):
        U=get_user_model()
        Membership.objects.bulk_create([Membership(event=self.e,user=U.objects.create_user('extra'+str(i)),role='student',display_name=str(i)) for i in range(99)])
        self.post('create',place='x',instruction='y',status=409)
    def test_cancel_and_restart(self):
        r=self.create();self.post('cancel',round_id=r,reason='Moved location');self.post('ack',actor=self.s,round_id=r,status=409);self.create()
    def test_cancel_cannot_hide_help(self):
        r=self.create();self.post('help',actor=self.s,round_id=r);self.post('cancel',round_id=r,reason='cancel',status=409)
    def test_only_one_open_round(self):
        self.create();self.post('create',place='x',instruction='y',status=409);self.assertEqual(Round.objects.count(),1)
    def test_malformed_fields(self):
        for change in [{'request_id':'bad'},{'expected_revision':True},{'expected_revision':-1},{'instruction':'x'*501},{'place':''},{'place':3},{'unknown':'x'}]:
            with self.subTest(change=change): self.post('create',status=400,**{'place':'p','instruction':'i',**change})
        self.c.force_authenticate(self.t)
        for body in ['[]','null','{"action":"create","action":"create"}','{"x":"'+'x'*33000+'"}']:
            self.assertEqual(self.c.post(self.base+'actions/',body,content_type='application/json').status_code,400)
    def test_audit_teacher_only(self):
        self.create();self.c.force_authenticate(self.s);self.assertEqual(self.c.get(self.base+'audit/').status_code,404)
        self.c.force_authenticate(self.t);r=self.c.get(self.base+'audit/');self.assertEqual(len(r.data['results']),1);self.assertEqual(r['Cache-Control'],'no-store')
    def test_list_scoped_to_membership(self):
        Event.objects.create(owner=self.other,name='secret');self.c.force_authenticate(self.s);r=self.c.get('/api/gather/events/')
        self.assertEqual([e['id'] for e in r.data['results']],[str(self.e.pk)])
    def test_transaction_rolls_back_on_receipt_failure(self):
        r=self.create();v=self.rev()
        with patch('gatherings.services.Receipt.objects.create',side_effect=RuntimeError('fault')):
            with self.assertRaises(RuntimeError): self.post('ack',actor=self.s,round_id=r)
        self.assertEqual(self.rev(),v);self.assertIsNone(Target.objects.get(member=self.m).acknowledged_at)
    def test_database_busy_returns_retryable_no_commit(self):
        with patch('gatherings.views.command',side_effect=retryable_database_error()):
            r=self.post('create',place='x',instruction='y',status=503);self.assertEqual(r['Retry-After'],'1')
        self.assertEqual(Receipt.objects.count(),0)
    def test_constraints(self):
        r=self.create()
        with self.assertRaises(IntegrityError),transaction.atomic(): Membership.objects.create(event=self.e,user=self.s,role='student',display_name='duplicate')
        with self.assertRaises(IntegrityError),transaction.atomic(): Round.objects.create(event=self.e,number=2,created_by=self.t,place='x',instruction='y')
        with self.assertRaises(IntegrityError),transaction.atomic(): Target.objects.create(round_id=r,member=self.m,display_name='duplicate')

    def test_operator_provision_audited_idempotent_and_frozen(self):
        from django.core.management import call_command
        from io import StringIO
        r=self.create();key=str(uuid.uuid4());v=self.rev()
        opts={'event':str(self.e.pk),'owner':self.t.username,'username':self.s.username,'display_name':'Updated display','role':'student','disable':True,'reason':'Account revoked','request_id':key,'stdout':StringIO()}
        call_command('set_gather_member',**opts);call_command('set_gather_member',**opts)
        self.m.refresh_from_db();self.assertFalse(self.m.active);self.assertEqual(self.rev(),v+1)
        self.assertEqual(Target.objects.filter(round_id=r).count(),2);self.assertEqual(Receipt.objects.filter(request_id=key).count(),1)
        self.assertEqual(Target.objects.get(member=self.m).display_name,'Student A')
    def test_operator_provision_rejects_wrong_owner_and_key_reuse(self):
        from django.core.management import call_command,CommandError
        from io import StringIO
        opts={'event':str(self.e.pk),'owner':self.other.username,'username':self.s.username,'display_name':'Name','role':'student','reason':'Correction','request_id':str(uuid.uuid4()),'stdout':StringIO()}
        with self.assertRaises(CommandError):call_command('set_gather_member',**opts)
        opts['owner']=self.t.username;call_command('set_gather_member',**opts)
        opts['role']='teacher'
        with self.assertRaises(CommandError):call_command('set_gather_member',**opts)
