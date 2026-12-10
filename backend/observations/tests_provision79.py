import hashlib,json,uuid
from unittest.mock import patch
from django.test import TestCase
from django.contrib.auth import get_user_model
from rest_framework.test import APIClient
from .models import Event
from fieldops.models import FieldAction
from fieldops.profiles import selected
from fieldops.storage import limits

class Provision79Tests(TestCase):
 def setUp(self):
  self.staff=get_user_model().objects.create_user('staff79',is_staff=True)
  self.student=get_user_model().objects.create_user('student79')
  self.other=get_user_model().objects.create_user('other79',is_staff=True)
  self.client=APIClient();self.client.force_authenticate(self.staff);self.url='/api/input/event-create/'
 def wire(self,profile='default',**kw):return json.dumps(dict(request_id=str(uuid.uuid4()),name='합성 행사79',profile=profile,**kw),ensure_ascii=False,separators=(',',':'))
 def post(self,wire,actor=None):return self.client.post(self.url,wire,content_type='application/json',HTTP_X_WORKFLOW_ACTOR=str((actor or self.staff).pk))
 def test_default_preserves_256_and_global_limits(self):
  before=limits();r=self.post(self.wire());self.assertEqual(r.status_code,201);self.assertEqual(r.data['phone_mib'],256);self.assertEqual(limits(),before);self.assertFalse(FieldAction.objects.filter(command__action='phone_storage_profile').exists())
 def test_explicit_four_profiles_audit_actor_and_keep_server_limits(self):
  before=limits()
  for key,mib in [('1h-1t',1536),('1h-3t',1536),('4h-1t',3072),('4h-3t',3072)]:
   r=self.post(self.wire(key));self.assertEqual(r.status_code,201);e=Event.objects.get(pk=r.data['event_id']);self.assertEqual(selected(e)['mib'],mib)
   rows=FieldAction.objects.filter(event=e);self.assertEqual(rows.count(),3);self.assertTrue(all(x.actor_id==self.staff.pk and x.created_at for x in rows));self.assertEqual(limits(),before)
 def test_lost_response_replay_is_one_event_and_exact_proof(self):
  wire=self.wire('4h-3t');a=self.post(wire);b=self.post(wire);self.assertEqual(b.status_code,200);self.assertEqual(a.data,b.data);self.assertEqual(Event.objects.count(),1);self.assertEqual(FieldAction.objects.count(),3)
  d=json.loads(wire);r=self.client.get(self.url,dict(request_id=d['request_id'],wire_sha256=hashlib.sha256(wire.encode()).hexdigest()),HTTP_X_WORKFLOW_ACTOR=str(self.staff.pk));self.assertEqual(r.data,a.data)
 def test_changed_bytes_same_id_conflict_preserves(self):
  wire=self.wire();self.post(wire);self.assertEqual(self.post(wire+' ').status_code,409);self.assertEqual(Event.objects.count(),1)
 def test_student_denied(self):
  self.client.force_authenticate(self.student);self.assertFalse(self.client.get(self.url).data['can_create']);self.assertEqual(self.post(self.wire(),self.student).status_code,403);self.assertEqual(Event.objects.count(),0)
 def test_actor_header_mismatch_denied(self):self.assertEqual(self.post(self.wire(),self.other).status_code,403)
 def test_other_actor_cannot_read_receipt(self):
  wire=self.wire();self.post(wire);self.client.force_authenticate(self.other)
  r=self.client.get(self.url,dict(request_id=json.loads(wire)['request_id'],wire_sha256=hashlib.sha256(wire.encode()).hexdigest()),HTTP_X_WORKFLOW_ACTOR=str(self.other.pk));self.assertEqual(r.data['state'],'not_recorded');self.assertNotIn('event_id',r.data)
 def test_bad_profile_rejected_without_event(self):self.assertEqual(self.post(self.wire('9h-99t')).status_code,400);self.assertEqual(Event.objects.count(),0)
 def test_audit_failure_rolls_back_event_and_profile(self):
  with patch('observations.provision79.FieldAction.objects.create',side_effect=RuntimeError('synthetic audit failure')):
   with self.assertRaises(RuntimeError):self.post(self.wire('1h-1t'))
  self.assertEqual(Event.objects.count(),0);self.assertEqual(FieldAction.objects.count(),0)
 def test_unknown_fields_rejected(self):self.assertEqual(self.post(self.wire(extra='no')).status_code,400)
 def test_inactive_staff_denied(self):
  self.staff.is_active=False;self.staff.save();self.assertEqual(self.post(self.wire()).status_code,403)
 def test_empty_body_is_400(self):self.assertEqual(self.post('').status_code,400)
