import uuid
from django.test import TestCase
from observations.models import Event
from . import tests as fixtures
from .models import Invitation

class DemoJoinTests(TestCase):
    setUp=fixtures.EnrollmentTests.setUp
    req=fixtures.EnrollmentTests.req
    rev=fixtures.EnrollmentTests.rev
    issue=fixtures.EnrollmentTests.issue

    def test_signed_target_bound_ten_minutes(self):
        self.issue()
        invite=Invitation.objects.get()
        self.assertAlmostEqual((invite.expires_at-invite.created_at).total_seconds(),600,delta=2)
        req={'token':self.token,'request_id':str(uuid.uuid4())}
        other=Event.objects.create(owner=self.t,name='Other synthetic')
        self.req(f'/api/enrollment/events/{other.pk}/claim/',req,self.s,404)
        self.req(self.base+'claim/',req,self.s)
        self.req(self.base+'claim/',{**req,'request_id':str(uuid.uuid4())},self.s,409)

    claim=fixtures.EnrollmentTests.claim
    decision=fixtures.EnrollmentTests.decision

    def test_revoke_timestamp_survives_and_closed_denial_is_audited(self):
        from operations.models import SosAudit
        from gatherings.models import EventState
        from django.utils import timezone
        self.issue();self.claim();self.decision();self.decision('revoke')
        inv=Invitation.objects.get()
        url=f'/api/operations/events/{self.e.pk}/commands/'
        body={'request_id':str(uuid.uuid4()),'action':'open_sos'}
        accepted=self.req(url,body,self.s)
        case=self.req(f'/api/operations/events/{self.e.pk}/cases/{accepted["case_id"]}/')['case']
        self.assertTrue(case['opened_while_removed'])
        self.assertEqual(timezone.datetime.fromisoformat(case['roster_removed_at']),inv.decided_at)
        EventState.objects.filter(event=self.e).update(ended_at=timezone.now())
        self.req(url,{**body,'request_id':str(uuid.uuid4())},self.s,404)
        self.assertTrue(SosAudit.objects.filter(kind='closed_removed_rejected').exists())

    def test_preview_identifies_event_without_consuming_or_disclosing_foreign_invite(self):
        self.issue()
        url='/api/enrollment/preview/'
        self.req(url,{'token':self.token},self.other,404)
        self.assertEqual(self.req(url,{'token':self.token},self.s)['event_id'],str(self.e.pk))
        self.assertEqual(Invitation.objects.get().status,'issued')
        self.claim()
        self.req(url,{'token':self.token},self.s,409)
