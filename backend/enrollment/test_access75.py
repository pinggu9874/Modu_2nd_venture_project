import json,uuid
from django.test import TestCase
from django.utils.crypto import get_random_string
from rest_framework.test import APIClient
from .models import EnrollmentReceipt
from . import tests as fixture

class AccessTests(TestCase):
    setUp=fixture.EnrollmentTests.setUp
    req=fixture.EnrollmentTests.req
    rev=fixture.EnrollmentTests.rev
    issue=fixture.EnrollmentTests.issue
    def test_csrf_real_session_on_issue_claim_and_operations(self):
        c=APIClient(enforce_csrf_checks=True);c.force_login(self.t)
        token=get_random_string(32);c.cookies['csrftoken']=token
        url=self.base+'invitations/'
        calls=[url,'/api/enrollment/preview/',self.base+'claim/',f'/api/operations/events/{self.e.pk}/commands/']
        for path in calls:
            self.assertEqual(c.post(path,{},format='json').status_code,403)
            self.assertNotEqual(c.post(path,{},format='json',HTTP_X_CSRFTOKEN=token).status_code,403)
        self.assertEqual(EnrollmentReceipt.objects.count(),0)
    def test_body_limit_and_credential_not_persisted(self):
        self.issue()
        stored=EnrollmentReceipt.objects.get()
        self.assertNotIn(self.token,json.dumps(stored.command));self.assertNotIn(self.token,json.dumps(stored.result))
        self.c.force_authenticate(self.s)
        res=self.c.post('/api/enrollment/preview/',{'token':'x'*65536},format='json')
        self.assertIn(res.status_code,(400,413));self.assertNotIn(b'x'*32,res.content)
