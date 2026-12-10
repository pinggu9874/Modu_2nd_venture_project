"""Opt-in PostgreSQL load trial. Only launched by backend_check.py in an empty tmpfs DB."""
import statistics,time,json,uuid
from concurrent.futures import ThreadPoolExecutor
from django.test import TransactionTestCase
from django.db import connection,close_old_connections
from django.contrib.auth import get_user_model
from observations.models import Event,Source
from observations.device_auth import issue_credential,DevicePrincipal
from . import services as s
from .models import StorageUsage
from .tests import uid

class Scale(TransactionTestCase):
    def fixture(self,label):
        t=get_user_model().objects.create_user(label);e=Event.objects.create(name=label,owner=t)
        src=Source.objects.create(event=e,device_label='fixture',modality='location',kind='smartphone')
        sid=uid();s.command(e.pk,t,dict(request_id=uid(),action='start_session',expected_revision=0,data=dict(session_id=sid,label=label,sources=[str(src.pk)])))
        cred,_,_=issue_credential(src.pk,t,dict(request_id=uid(),label='fixture'))
        return (e.pk,src.pk,sid,cred.pk)
    def test_million(self):
        from django.utils import timezone
        a=self.fixture('a');b=self.fixture('b')
        with connection.cursor() as c:
            c.execute("""INSERT INTO fieldops_fieldpacket(id,binding_id,credential_id,request_id,sequence,boot_id,monotonic_ms,observed_at,received_at,kind,payload,digest,size,clock_skew)
                SELECT gen_random_uuid(),%s,%s,gen_random_uuid(),n,%s,n,now(),now(),'status','{}','benchmark',1,false FROM generate_series(1,1000000) n""",[a[1],a[3],uid()])
            c.execute('ANALYZE fieldops_fieldpacket')
        for key in ['global','event:'+str(a[0]),'source:'+str(a[1])]:
            StorageUsage.objects.create(scope=key,field_bytes=1000000,field_packets=1000000)
        def run(f):
            close_old_connections();ev,src,sid,cred=f;lat=[];boot=uid()
            try:
                for seq in range(100):
                    p=dict(session_id=sid,request_id=uid(),boot_id=boot,sequence=seq,kind='status',observed_at=timezone.now().isoformat(),monotonic_ms=seq,payload=dict(battery_percent=80,permission='granted',connection='connected'))
                    ts=time.perf_counter();s.ingest(DevicePrincipal(cred,src),ev,src,p);lat.append((time.perf_counter()-ts)*1000)
            finally:connection.close()
            return lat
        start=time.perf_counter();single=run(a);single_t=time.perf_counter()-start
        start=time.perf_counter()
        with ThreadPoolExecutor(2) as pool:both=list(pool.map(run,[a,b]))
        both_t=time.perf_counter()-start
        p95=lambda v:round(sorted(v)[int(len(v)*.95)-1],2)
        print('SCALE68 '+json.dumps({'base':1000000,'single_p95_ms':p95(single),'two_event_p95_ms':p95(both[0]+both[1]),'single_rows_s':round(100/single_t,2),'two_event_rows_s':round(200/both_t,2)}))
        self.assertEqual(StorageUsage.objects.get(pk='global').field_packets,1000300)
