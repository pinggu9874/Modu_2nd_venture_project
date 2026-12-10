import json, uuid
from django.test import TestCase
from django.contrib.auth import get_user_model
from rest_framework.test import APIClient
from observations.models import Event
from fieldops.models import FieldAction
from fieldwork.models import WorkReceipt

class ExportBoundaryTests(TestCase):
    def test_report_only_lists_identity_and_action_for_nested_evidence(self):
        actor=get_user_model().objects.create_user('private-export-review')
        event=Event.objects.create(owner=actor,name='Synthetic')
        data={'pcm':'raw-marker-71','token':'synthetic-private-marker','lat':1.23456,'lon':128.717171,
              'model_output':{'more':[{'notes':'private-note-marker'}]}}
        cmd={'action':'create','data':data}
        WorkReceipt.objects.create(event=event,actor=actor,request_id=uuid.uuid4(),digest='a'*64,
            command=cmd,result=data,before=data)
        FieldAction.objects.create(event=event,actor=actor,request_id=uuid.uuid4(),digest='b'*64,
            command={'action':'plan','data':data},result=data)
        c=APIClient();c.force_authenticate(actor)
        r=c.get('/api/work/events/'+str(event.pk)+'/report/')
        self.assertEqual(r.status_code,200)
        wire=json.dumps(r.data,ensure_ascii=False)
        for text in ('raw-marker-71','synthetic-private-marker','1.23456','128.717171','private-note-marker'):
            self.assertNotIn(text,wire)
        self.assertEqual({item['action'] for item in r.data['results']},{'create','plan'})
        self.assertEqual(WorkReceipt.objects.get().before,data)
        self.assertEqual(FieldAction.objects.get().result,data)

