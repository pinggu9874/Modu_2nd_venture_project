"""Regression tests for ambiguous JSON at both teacher and device ingestion boundaries."""
from io import BytesIO
import json,uuid
from django.contrib.auth import get_user_model
from django.test import TestCase,SimpleTestCase
from rest_framework.exceptions import ParseError
from rest_framework.test import APIClient
from .views import BoundedJSONParser
from .models import Event,Source,Observation
from .device_auth import issue_credential

class StrictJSONParserTests(SimpleTestCase):
    def parse(self,raw):return BoundedJSONParser().parse(BytesIO(raw))
    def test_duplicate_root_key_with_null_first_value(self):
        with self.assertRaises(ParseError):self.parse(b'{"x":null,"x":2}')
    def test_nested_duplicate_key_in_array(self):
        with self.assertRaises(ParseError):self.parse(b'{"items":[{"a":1,"a":2}]}')
    def test_escaped_key_matches_plain_key(self):
        with self.assertRaises(ParseError):self.parse(b'{"request_id":"x","request_\\u0069d":"y"}')
    def test_repeated_key_in_separate_objects_is_valid(self):
        self.assertEqual(self.parse(b'{"items":[{"x":1},{"x":2}]}'),{"items":[{"x":1},{"x":2}]})
    def test_unicode_and_escaped_controls_are_valid(self):
        self.assertEqual(self.parse(json.dumps({"label":"한글","x":"\n"}).encode()),{"label":"한글","x":"\n"})
    def test_exact_body_boundary(self):
        self.assertEqual(self.parse(b'{}'+b' '*32766),{})
        with self.assertRaises(ParseError):self.parse(b'{}'+b' '*32767)
    def test_invalid_utf8_is_redacted(self):
        with self.assertRaises(ParseError) as error:self.parse(b'{"secret":"\xff"}')
        self.assertNotIn("secret",str(error.exception))
    def test_deep_json_returns_parse_error_instead_of_recursion_error(self):
        with self.assertRaises(ParseError):self.parse(b'['*2000+b'0'+b']'*2000)
    def test_nesting_limit_boundary_is_explicit(self):
        self.parse(b'['*64+b'0'+b']'*64)
        with self.assertRaises(ParseError):self.parse(b'['*65+b'0'+b']'*65)

class StrictJSONIngestionTests(TestCase):
    def setUp(self):
        self.owner=get_user_model().objects.create_user("strict-json")
        self.event=Event.objects.create(owner=self.owner,name="synthetic")
        self.source=Source.objects.create(event=self.event,device_label="fixture",kind="development",modality="location")
        _,self.token,_=issue_credential(self.source.id,self.owner,{"request_id":str(uuid.uuid4()),"label":"strict","ttl_minutes":60})
    def test_both_authenticated_routes_reject_ambiguous_input_without_database_write(self):
        body=json.dumps({"request_id":str(uuid.uuid4()),"schema_version":"1.0","observed_at":None,
             "status":"observed","payload":{"latitude":0,"longitude":0,"accuracy_m":1}})
        variants=[body[:-1]+',"request_id":"'+str(uuid.uuid4())+'"}',
                  body.replace('"latitude": 0','"latitude": 0, "latitude": 1')]
        for route in ("input","device"):
            c=APIClient()
            if route=="input":c.force_authenticate(self.owner)
            else:c.credentials(HTTP_AUTHORIZATION="Device "+self.token,HTTP_X_INPUT_ORIGIN="software_fixture")
            url=f"/api/{route}/events/{self.event.id}/sources/{self.source.id}/observations/"
            for raw in variants:
                with self.subTest(route=route,raw_kind=variants.index(raw)):
                    response=c.post(url,raw,content_type="application/json")
                    self.assertEqual(response.status_code,400)
                    self.assertEqual(Observation.objects.count(),0)
                    self.assertNotIn(self.token,response.content.decode())

