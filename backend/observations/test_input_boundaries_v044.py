"""P2 B1/B2: malformed text never mutates records or authentication state."""
import copy
import json
import uuid
from django.contrib.auth import get_user_model
from django.test import TestCase, SimpleTestCase, Client
from django.contrib.sessions.models import Session
from rest_framework.exceptions import ValidationError
from rest_framework.test import APIClient
from observations.json_input import decode_json, InvalidJSONInput, valid_text
from observations.models import Event
from gatherings.models import Membership, EventState, Round, Target, Receipt, RosterChange
from gatherings import services as gather, roster
from enrollment import services as enrollment
from enrollment.models import Invitation, EnrollmentReceipt


def encode(data):
    return json.dumps(data, ensure_ascii=True, separators=(',', ':')).encode('ascii')


class DecoderTests(SimpleTestCase):
    def test_valid_unicode_and_whitespace_are_lossless(self):
        data={'한글 키': ['  메모 🙂\n\t  ', 'e\u0301', 'é', '\u200b', '\U0010ffff'], 'n':1, 'b':False}
        self.assertEqual(decode_json(json.dumps(data,ensure_ascii=False).encode()), data)
        self.assertEqual(decode_json(encode(data)), data)

    def test_invalid_unicode_at_every_depth_and_key(self):
        for text in ['\x00','\ud800','\udfff','x\ud800y']:
            for data in [{'x':text},{text:'x'},{'nested':[{'x':text}]}]:
                with self.subTest(text=repr(text),data_type=type(data).__name__),self.assertRaises(InvalidJSONInput):
                    decode_json(encode(data))

    def test_duplicate_keys_at_root_and_nested_are_rejected(self):
        for raw in [b'{"x":1,"x":2}',b'{"x":[{"y":1,"y":2}]}',b'{"x":1,"\\u0078":2}']:
            with self.subTest(raw=raw),self.assertRaises(InvalidJSONInput):decode_json(raw)

    def test_depth_boundaries_and_extreme_decoder_recursion(self):
        self.assertEqual(decode_json(b'['*64+b'0'+b']'*64),self.nested(64))
        for depth in [65,1100,15000]:
            with self.subTest(depth=depth),self.assertRaises(InvalidJSONInput):decode_json(b'['*depth+b'0'+b']'*depth)

    @staticmethod
    def nested(depth):
        value=0
        for _ in range(depth):value=[value]
        return value

    def test_byte_limit_and_invalid_utf8(self):
        self.assertEqual(len(decode_json(b'"'+b'a'*32766+b'"')),32766)
        for raw in [b'"'+b'a'*32767+b'"',b'{"x":"\xff"}',b'\xff\xfe{}',b'{}\x00']:
            with self.subTest(size=len(raw)),self.assertRaises(InvalidJSONInput):decode_json(raw)

    def test_nonfinite_and_huge_integer_rejected(self):
        for raw in [b'NaN',b'Infinity',b'-Infinity',b'1e999',b'-1e999',b'1'*10000]:
            with self.subTest(size=len(raw)),self.assertRaises(InvalidJSONInput):decode_json(raw)

    def test_charset_is_utf8_only(self):
        for charset in ['utf-16','latin-1','unknown-encoding']:
            with self.subTest(charset=charset),self.assertRaises(InvalidJSONInput):decode_json(b'{}',charset)
        self.assertEqual(decode_json(b'{}','UTF_8'),{})

    def test_text_helper_does_not_coerce_or_normalize(self):
        self.assertTrue(valid_text('  한글🙂\n  '))
        for value in [None,1,True,[],{},'a\x00','\udfff']:self.assertFalse(valid_text(value))


class LegacyBoundaryTests(TestCase):
    def setUp(self):
        U=get_user_model();self.teacher=U.objects.create_user('v044-teacher',is_staff=True)
        self.student=U.objects.create_user('v044-student');self.applicant=U.objects.create_user('v044-applicant')
        self.event=Event.objects.create(owner=self.teacher,name='v044 synthetic');self.member=Membership.objects.create(event=self.event,user=self.student,role='student',display_name='합성 학생')
        self.c=APIClient();self.c.force_authenticate(self.teacher);self.c.credentials(HTTP_X_WORKFLOW_ACTOR=str(self.teacher.pk))
        self.base=f'/api/gather/events/{self.event.pk}/';self.invite=f'/api/enrollment/events/{self.event.pk}/invitations/'

    def snapshot(self):
        models=[Event,Membership,EventState,Round,Target,Receipt,RosterChange,Invitation,EnrollmentReceipt]
        return json.dumps({m.__name__:list(m.objects.order_by('pk').values()) for m in models},sort_keys=True,default=str)

    def body(self,action,**kw):
        state=EventState.objects.filter(event=self.event).first()
        return dict(action=action,request_id=str(uuid.uuid4()),expected_revision=state.revision if state else 0,**kw)

    def post(self,url,data):return self.c.post(url,encode(data),content_type='application/json')

    def round(self):
        b=self.body('create',place='  장소🙂  ',instruction='  한글 안내\n  ')
        self.assertEqual(self.post(self.base+'actions/',b).status_code,200)
        return Round.objects.get(event=self.event)

    def rejected_preserved(self,url,data):
        before=self.snapshot();raw=encode(data);r=self.c.post(url,raw,content_type='application/json')
        self.assertEqual(r.status_code,400);self.assertEqual(self.snapshot(),before)
        self.assertNotIn('Traceback',r.content.decode());self.assertEqual(encode(data),raw)

    def test_gather_create_bad_place_and_instruction(self):
        for field in ['place','instruction']:
            for text in ['text\x00','text\ud800','text\udfff']:
                data=self.body('create',place='Gate',instruction='Meet');data[field]=text
                with self.subTest(field=field,text=repr(text)):self.rejected_preserved(self.base+'actions/',data)

    def test_roster_all_bad_reason_forms_preserve_history(self):
        r=self.round();target=r.targets.get()
        for text in ['bad\x00','bad\ud800','bad\udfff']:
            data=self.body('set_attendance',round_id=str(r.pk),target_id=str(target.pk),disposition='absent',reason=text,verified=True)
            self.rejected_preserved(self.base+'roster/actions/',data)

    def test_enrollment_bad_display_name_and_username(self):
        for field in ['display_name','username']:
            for text in ['bad\x00','bad\ud800','bad\udfff']:
                b=dict(request_id=str(uuid.uuid4()),username=self.applicant.username,display_name='학생',ttl_minutes=10,expected_event_revision=0);b[field]=text
                self.rejected_preserved(self.invite,b)

    def test_enrollment_bad_claim_token_preserves_records(self):
        for text in ['bad\x00','bad\ud800','bad\udfff']:
            self.rejected_preserved('/api/enrollment/claim/',dict(request_id=str(uuid.uuid4()),token=text))

    def test_recovery_bad_original_command_never_rewrites_receipts(self):
        self.round()
        b=self.body('create',place='bad\x00',instruction='Meet')
        for text in ['bad\x00','bad\ud800']:
            b['place']=text;self.rejected_preserved(self.base+'recovery/',{'kind':'gather','command':b})

    def test_valid_unicode_command_replay_is_byte_preserving(self):
        b=self.body('create',place='  한국🙂  ',instruction='e\u0301 와 é\n')
        a=self.post(self.base+'actions/',b);self.assertEqual(a.status_code,200);before=self.snapshot()
        again=self.post(self.base+'actions/',b);self.assertEqual(again.status_code,200);self.assertTrue(again.data['replayed']);self.assertEqual(self.snapshot(),before)
        row=Round.objects.get(event=self.event);self.assertEqual(row.place,b['place']);self.assertEqual(row.instruction,b['instruction'])
        proof=self.post(self.base+'recovery/',{'kind':'gather','command':b});self.assertEqual(proof.status_code,200);self.assertEqual(proof.data['state'],'committed')
        self.assertEqual(proof.data['confirmation']['command_digest'],a.data['confirmation']['command_digest'])

    def test_direct_legacy_validators_reject_bad_text_without_repair(self):
        for text in ['bad\x00','bad\ud800','bad\udfff']:
            commands=[(gather.validate,self.body('create',place=text,instruction='a')),
                      (roster.validate,self.body('set_attendance',round_id=str(uuid.uuid4()),target_id=str(uuid.uuid4()),disposition='absent',reason=text,verified=True)),
                      (lambda b:enrollment.validate(b,'issue'),dict(request_id=str(uuid.uuid4()),username=self.applicant.username,display_name=text,ttl_minutes=10,expected_event_revision=0))]
            for validate,body in commands:
                original=copy.deepcopy(body)
                with self.assertRaises(ValidationError):validate(body)
                self.assertEqual(body,original)

    def test_parser_duplicate_and_deep_no_business_mutation(self):
        for raw in [b'{"action":"create","action":"cancel"}',b'{"x":'+b'['*65+b'0'+b']'*65+b'}',b'{"x":"\xff"}']:
            before=self.snapshot();r=self.c.post(self.base+'actions/',raw,content_type='application/json');self.assertEqual(r.status_code,400);self.assertEqual(self.snapshot(),before)

    def test_actor_mismatch_denied_before_command_mutation(self):
        before=self.snapshot();self.c.credentials(HTTP_X_WORKFLOW_ACTOR=str(self.student.pk))
        r=self.post(self.base+'actions/',self.body('create',place='Gate',instruction='Meet'))
        self.assertEqual(r.status_code,403);self.assertEqual(str(r.data['code']),'actor_changed');self.assertEqual(self.snapshot(),before)


class LoginBoundaryTests(TestCase):
    def setUp(self):
        U=get_user_model();self.password='synthetic-test-password-44'
        self.a=U.objects.create_user('v044-login-A',password=self.password)
        self.b=U.objects.create_user('v044-login-B',password=self.password)
        self.c=Client(enforce_csrf_checks=True);self.csrf=self.c.get('/api/input/session/').json()['csrf_token']
        self.url='/api/input/session/login/'

    def post(self,data=None,raw=None,**headers):
        return self.c.post(self.url,raw if raw is not None else encode(data),content_type='application/json',HTTP_X_CSRFTOKEN=self.csrf,**headers)

    def session(self):return self.c.get('/api/input/session/').json()

    def rejected_login(self,raw):
        before=list(Session.objects.values());r=self.post(raw=raw);self.assertEqual(r.status_code,400);self.assertEqual(list(Session.objects.values()),before);self.assertFalse(self.session()['authenticated']);self.assertEqual(r.json(),{'detail':'Invalid login request'})

    def test_login_nul_and_surrogates_in_each_credential(self):
        for field in ['username','password']:
            for text in ['bad\x00','bad\ud800','bad\udfff']:
                data={'username':self.a.username,'password':self.password};data[field]=text;self.rejected_login(encode(data))

    def test_duplicate_credential_keys_no_last_value_login(self):
        raw=b'{"username":"wrong","username":'+encode(self.a.username)+b',"password":'+encode(self.password)+b'}'
        self.rejected_login(raw)
        raw=b'{"username":'+encode(self.a.username)+b',"password":"wrong","password":'+encode(self.password)+b'}'
        self.rejected_login(raw)

    def test_login_deep_json_all_previous_boundaries(self):
        for depth in [65,1100,15000]:self.rejected_login(b'['*depth+b'0'+b']'*depth)

    def test_login_byte_cap_invalid_utf8_and_nonfinite(self):
        for raw in [b' '*32769,b'{"username":"\xff","password":"x"}',b'{"username":NaN,"password":"x"}',b'{"username":1e999,"password":"x"}']:self.rejected_login(raw)

    def test_login_missing_or_wrong_csrf_stays_403(self):
        body=encode({'username':self.a.username,'password':self.password})
        self.assertEqual(self.c.post(self.url,body,content_type='application/json').status_code,403)
        self.assertEqual(self.c.post(self.url,b'['*15000+b'0'+b']'*15000,content_type='application/json').status_code,403)
        self.assertFalse(self.session()['authenticated'])

    def test_valid_login_and_bad_password_contract_unchanged(self):
        self.assertEqual(self.post({'username':self.a.username,'password':'wrong'}).status_code,403)
        r=self.post({'username':self.a.username,'password':self.password});self.assertEqual(r.status_code,200);self.assertEqual(r.json()['user_id'],self.a.pk)

    def test_valid_unicode_credentials_preserved(self):
        u=get_user_model().objects.create_user('한글사용자🙂',password='  비밀번호🙂 e\u0301  ')
        r=self.post({'username':u.username,'password':'  비밀번호🙂 e\u0301  '});self.assertEqual(r.status_code,200);self.assertEqual(r.json()['user_id'],u.pk)

    def test_authenticated_invalid_login_keeps_session(self):
        r=self.post({'username':self.a.username,'password':self.password});self.csrf=r.json()['csrf_token'];key=self.c.session.session_key
        r=self.post(raw=b'{"username":"bad\\u0000","password":"bad"}');self.assertEqual(r.status_code,400);self.assertEqual(self.c.session.session_key,key);self.assertEqual(self.session()['user_id'],self.a.pk)

    def test_actor_mismatch_login_does_not_switch_session(self):
        r=self.post({'username':self.b.username,'password':self.password});self.csrf=r.json()['csrf_token'];key=self.c.session.session_key
        r=self.post({'username':self.a.username,'password':self.password},HTTP_X_WORKFLOW_ACTOR=str(self.a.pk));self.assertEqual(r.status_code,403);self.assertEqual(r.json()['code'],'actor_changed');self.assertEqual(self.c.session.session_key,key);self.assertEqual(self.session()['user_id'],self.b.pk)

    def test_actor_mismatch_logout_does_not_destroy_other_session(self):
        r=self.post({'username':self.b.username,'password':self.password});self.csrf=r.json()['csrf_token'];key=self.c.session.session_key
        r=self.c.post('/api/input/session/logout/',data=b'{}',content_type='application/json',HTTP_X_CSRFTOKEN=self.csrf,HTTP_X_WORKFLOW_ACTOR=str(self.a.pk));self.assertEqual(r.status_code,403);self.assertEqual(r.json()['code'],'actor_changed');self.assertEqual(self.c.session.session_key,key);self.assertEqual(self.session()['user_id'],self.b.pk)
        r=self.c.post('/api/input/session/logout/',data=b'{}',content_type='application/json',HTTP_X_CSRFTOKEN=self.csrf,HTTP_X_WORKFLOW_ACTOR=str(self.b.pk));self.assertEqual(r.status_code,200);self.assertFalse(self.session()['authenticated'])

    def test_non_json_login_and_extra_fields_remain_rejected(self):
        self.assertEqual(self.c.post(self.url,'username=x',content_type='text/plain',HTTP_X_CSRFTOKEN=self.csrf).status_code,415)
        self.rejected_login(encode({'username':self.a.username,'password':self.password,'extra':'x'}))
