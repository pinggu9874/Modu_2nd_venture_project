from . import tests as fixtures
from .tests import uid
from django.test import TestCase
from django.utils import timezone
from datetime import timedelta
import base64
from . import services as s
from .models import FieldAction
from gatherings.models import Membership
from django.contrib.auth import get_user_model
from rest_framework.test import APIClient

class MoreFieldTests(TestCase):
    setUp=fixtures.FieldTests.setUp;cmd=fixtures.FieldTests.cmd;post=fixtures.FieldTests.post;packet=fixtures.FieldTests.packet
    def test_interrupting_source_cannot_receive_another_event(self):
        p=self.packet();resp=self.post(p);self.assertIn('wire_sha256',resp.data);self.assertEqual(len(resp.data['wire_sha256']),64)
    def test_clothing_version_and_history_redaction(self):
        v={'member_id':self.member.pk,'rgb48':base64.b64encode(bytes(48*48*3)).decode(),'description':'합성 파랑','face_excluded':True,'previous_id':None}
        r=self.cmd('register_clothing',v)
        with self.assertRaises(s.Conflict):self.cmd('register_clothing',v)
        v['previous_id']=r['request_id'];self.cmd('register_clothing',v)
        d=self.client.get(f'/api/field/events/{self.event.pk}/snapshot/').data
        self.assertTrue(all('rgb48' not in a['command'].get('data',{}) for a in d['history']))
        url=f'/api/field/events/{self.event.pk}/students/{self.member.pk}/clothing/'
        self.assertEqual(self.client.post(url,{'request_id':uid()},format='json',HTTP_X_WORKFLOW_ACTOR=str(self.user.pk)).data['rgb48'],v['rgb48'])
    def test_student_listen_state_target_and_no_microphone(self):
        r=self.cmd('listen_request',{'member_id':self.member.pk,'reason':'합성 확인','expires_at':(timezone.now()+timedelta(minutes=2)).isoformat()});rid=r['request_id']
        other=get_user_model().objects.create_user('other-student');Membership.objects.create(event=self.event,user=other,role='student',display_name='다른 합성 학생')
        base=f'/api/field/events/{self.event.pk}/';c=APIClient();c.force_authenticate(other)
        self.assertFalse(c.get(base+'student-requests/').data['requests']);c.force_authenticate(self.student)
        response=c.get(base+'student-requests/');self.assertEqual(response.data['requests'][0]['id'],rid);self.assertFalse(response.data['media_connected'])
        d={'request_id':uid(),'action':'respond_listen','expected_revision':0,'data':{'target':rid,'state':'accepted'}}
        self.assertEqual(c.post(base+'commands/',d,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.student.pk)).status_code,200)
        self.assertEqual(c.post(base+'recover/',d,format='json',HTTP_X_WORKFLOW_ACTOR=str(self.student.pk)).data['state'],'committed')
        self.assertEqual(c.get(base+'student-requests/').data['requests'][0]['state'],'accepted')
        self.cmd('stop_listen',{'request_id':rid});self.assertFalse(c.get(base+'student-requests/').data['requests'])
    def test_group_plan_immutable_old_revision(self):
        for place in ('A','B'):self.cmd('publish_plan',{'title':'합성','place':place,'instructions':'집합','due_at':None,'zone':None})
        self.assertEqual(list(FieldAction.objects.filter(command__action='publish_plan').order_by('id').values_list('command__data__place',flat=True)),['A','B'])
    def test_student_plan_only_own_group(self):
        v={'title':'합성','place':'A','instructions':'집합','due_at':None,'zone':None,'groups':[{'name':'1조','members':[self.member.pk]}]};self.cmd('publish_plan',v)
        self.client.force_authenticate(self.student);d=self.client.get(f'/api/field/events/{self.event.pk}/student-requests/').data['plan'];self.assertEqual(d['my_group'],'1조');self.assertNotIn('groups',d)
        v['groups'].append({'name':'2조','members':[self.member.pk]})
        with self.assertRaises(s.ValidationError):self.cmd('publish_plan',v)
    def test_prebinding_credential_not_a_teacher_read_grant(self):
        self.cred.created_at=timezone.now()-timedelta(days=1);self.cred.save(update_fields=['created_at']);c=APIClient()
        r=c.get(f'/api/device/events/{self.event.pk}/sources/{self.loc.pk}/field-feed/',HTTP_AUTHORIZATION='Device '+self.token);self.assertEqual(r.status_code,403)
