from django.test import TestCase
from . import tests as field
from .views import device_status

class HealthContract(TestCase):
    setUp=field.FieldTests.setUp
    cmd=field.FieldTests.cmd
    packet=field.FieldTests.packet
    post=field.FieldTests.post

    def health(self,**fields):
        return self.packet(kind='status',payload=dict(battery_percent=66,permission='granted',connection='connected',**fields))

    def test_legacy_status_unknown(self):
        self.assertEqual(self.post(self.health()).status_code,200)
        status=device_status(self.event)[0]
        self.assertIsNone(status['glasses_battery_percent'])
        self.assertIsNone(status['phone_temperature_c'])

    def test_valid_and_replayed(self):
        packet=self.health(phone_temperature_deci_c=421,glasses_battery_percent=8,
            video_received=dict(width=720,height=1280,fps_x100=2400,bitrate_bps=622000,window_ms=1100))
        receipt=self.post(packet);self.assertEqual(receipt.status_code,200)
        self.assertEqual(self.post(packet).data,receipt.data)
        status=device_status(self.event)[0]
        self.assertEqual((status['phone_temperature_c'],status['glasses_battery_percent']),(42.1,8))

    def test_out_of_range_or_wrong_types(self):
        for fields in [dict(glasses_battery_percent=0),dict(glasses_battery_percent=True),dict(phone_temperature_deci_c=9999),dict(video_received={})]:
            with self.subTest(fields=fields):self.assertEqual(self.post(self.health(**fields)).status_code,400)
