import uuid
from django.contrib.auth import get_user_model
from django.test import TestCase
from rest_framework.test import APIClient
from observations.models import Event
from gatherings.models import Membership, EventState
from operations.models import SafetyCase, SafetyAction, SosAudit
from django.utils import timezone


class SosFeedTests(TestCase):
    def setUp(self):
        user=get_user_model()
        self.owner=user.objects.create_user('feed-owner')
        self.teacher=user.objects.create_user('feed-teacher')
        self.student=user.objects.create_user('feed-student')
        self.other=user.objects.create_user('feed-other')
        self.event=Event.objects.create(owner=self.owner,name='Synthetic feed')
        self.member=Membership.objects.create(event=self.event,user=self.student,role='student',display_name='합성 학생')
        self.tm=Membership.objects.create(event=self.event,user=self.teacher,role='teacher',display_name='합성 교사')
        self.path=f'/api/operations/events/{self.event.pk}/sos-feed/'
        self.client=APIClient()

    def seed(self,n,start=1):
        SafetyCase.objects.bulk_create([SafetyCase(event=self.event,member=self.member,sequence=i,origin='student_sos',opened_by=self.student,stage_at_open='activity') for i in range(start,start+n)])

    def read(self,query='',actor=None,status=200):
        self.client.force_authenticate(actor or self.teacher)
        response=self.client.get(self.path+query)
        self.assertEqual(response.status_code,status,response.data)
        return response

    def test_three_pages_and_new_arrival_exact_251_without_duplicates(self):
        self.seed(250);cursor='0';seen=[]
        for count in (100,100,50):
            response=self.read('?after='+cursor);data=response.data
            self.assertEqual(len(data['results']),count)
            self.assertIn('no-store',response['Cache-Control'])
            seen.extend(r['id'] for r in data['results']);cursor=data['next_cursor']
        self.assertEqual(len(set(seen)),250);self.assertEqual(cursor,'250')
        self.seed(1,251);data=self.read('?after='+cursor).data
        self.assertEqual([c['sequence_cursor'] for c in data['results']],['251'])
        empty=self.read('?after=251').data
        self.assertEqual(empty['results'],[]);self.assertEqual(empty['next_cursor'],'251')
        self.assertEqual(SafetyAction.objects.count()+SosAudit.objects.count(),0)

    def test_teacher_owner_only_and_every_request_reauthorizes(self):
        self.seed(1);self.read(actor=self.owner)
        self.read(actor=self.student,status=404);self.read(actor=self.other,status=404)
        self.tm.active=False;self.tm.save(update_fields=['active'])
        self.read(status=404)
        self.owner.is_active=False;self.owner.save(update_fields=['is_active'])
        self.read(actor=self.owner,status=404)
        self.client.force_authenticate(None)
        self.assertIn(self.client.get(self.path).status_code,(401,403))

    def test_cross_event_and_teacher_calls_never_leak(self):
        self.seed(2)
        e=Event.objects.create(owner=self.other,name='Other synthetic event')
        m=Membership.objects.create(event=e,user=self.other,role='student',display_name='Other')
        SafetyCase.objects.create(event=e,member=m,sequence=3,origin='student_sos',opened_by=self.other,stage_at_open='activity')
        SafetyCase.objects.create(event=self.event,member=self.member,sequence=4,origin='teacher_call',opened_by=self.owner,stage_at_open='activity')
        rows=self.read().data['results']
        self.assertEqual(len(rows),2);self.assertTrue(all(r['event_id']==str(self.event.pk) for r in rows))
        self.path=f'/api/operations/events/{e.pk}/sos-feed/'
        self.read(status=404)

    def test_invalid_cursors_and_unknown_fields_fail_closed(self):
        for query in ('?after=-1','?after=1.5','?after=nan','?after=','?after=9223372036854775808','?after=１','?after=1&after=2','?before=1','?after='+'9'*200):
            with self.subTest(query=query):self.read(query,status=400)

    def test_ended_event_and_large_cursor_keep_precise_read_only_history(self):
        self.seed(1,9007199254740993)
        EventState.objects.create(event=self.event,ended_at=timezone.now())
        data=self.read('?after=9007199254740992').data
        self.assertEqual(data['next_cursor'],'9007199254740993')
        self.assertEqual(data['results'][0]['sequence_cursor'],'9007199254740993')
        self.assertEqual(self.read('?after=9223372036854775807').data['results'],[])

    def test_snapshot_highwater_resumes_new_sos_after_existing_open_window(self):
        from operations.services import command
        for _ in range(80):
            command(self.event.pk,self.student,{'action':'open_sos','request_id':str(uuid.uuid4()),'message':'Synthetic'})
        self.client.force_authenticate(self.teacher)
        snapshot=self.client.get(self.path.replace('sos-feed/','snapshot/')).data
        self.assertEqual(len(snapshot['cases']),50)
        self.assertTrue(snapshot['cases_has_more'])
        next_case=command(self.event.pk,self.student,{'action':'open_sos','request_id':str(uuid.uuid4()),'message':'New synthetic SOS'})
        data=self.read('?after='+str(snapshot['event_revision'])).data
        self.assertEqual([c['id'] for c in data['results']],[next_case['case_id']])

    def test_snapshot_supported_highwater_is_string_and_next_sos_resumes(self):
        value=2147483646  # EventState is int32; larger state is rejected by PostgreSQL.
        EventState.objects.create(event=self.event,revision=value)
        self.client.force_authenticate(self.teacher)
        data=self.client.get(self.path.replace('sos-feed/','snapshot/')).data
        self.assertEqual(data['event_revision_cursor'],str(value))
        self.seed(1,value+1)
        feed=self.read('?after='+data['event_revision_cursor']).data
        self.assertEqual(feed['results'][0]['sequence_cursor'],str(value+1))
