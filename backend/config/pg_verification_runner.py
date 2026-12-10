"""Write actual PostgreSQL test outcomes without altering historical SQLite proof."""
import json,os
from pathlib import Path
from django.db import connection
from django.test.runner import DiscoverRunner

class Runner(DiscoverRunner):
    def setup_databases(self,**kwargs):
        if connection.vendor!='postgresql':raise RuntimeError('PostgreSQL required')
        return super().setup_databases(**kwargs)

    def suite_result(self,suite,result,**kwargs):
        proof={'database':connection.vendor,'run':result.testsRun,
               'passed':result.testsRun-len(result.skipped)-len(result.failures)-len(result.errors),
               'skipped':[(str(t),r) for t,r in result.skipped],
               'failures':[(str(t),r) for t,r in result.failures],
               'errors':[(str(t),r) for t,r in result.errors],
               'success':result.wasSuccessful()}
        Path(os.environ['PG_PROOF']).write_text(json.dumps(proof,indent=2)+'\n',encoding='utf-8')
        return super().suite_result(suite,result,**kwargs)
