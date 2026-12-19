from datetime import datetime,timedelta,timezone
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from contextlib import contextmanager
from types import SimpleNamespace
from unittest.mock import patch
from aiu06.serial_identity import AI,BASE_CONFIG,canonical,sources
from aiu06.serial_runtime import SerialError
from aiu06.serial_product_window import ProductWindow,read_permit,verify_product_case


class ProductWindowTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.root=Path(self.temp.name)
        patcher=patch('aiu06.serial_product_window.ROOT',self.root);patcher.start();self.addCleanup(patcher.stop)
        self.path=self.root/'approval.json'
        self.value=dict(approved=True,scope='AIU06_SERIAL_STAGING_MODEL_PHASES',source=sources(),
            generation='ff6606a1-720b-4007-bf53-772fd4dd7f10',expires_at_utc=(datetime.now(timezone.utc)+timedelta(minutes=5)).isoformat(),
            max_cold_starts=1,paid=False,demo_restart=False,cutover=False,basis='UNIT_FIXTURE_NO_MODELS')
        self.write()

    def write(self):self.path.write_bytes(canonical(self.value))

    def test_exact_source_finite_single_activation_and_single_child_claim(self):
        window=ProductWindow(self.path)
        with self.assertRaises(FileExistsError):ProductWindow(self.path)
        startup=window.claim('a'*64)
        self.assertFalse(window.available())
        with self.assertRaises(SerialError):window.claim('a'*64)
        with patch('aiu06.serial_product_window.os.getppid',return_value=os.getpid()):
            with self.assertRaisesRegex(SerialError,'CASE_BINDING'):verify_product_case(startup['serial_grant_path'],'b'*64)
            verify_product_case(startup['serial_grant_path'],'a'*64)
            with self.assertRaises(FileExistsError):verify_product_case(startup['serial_grant_path'],'a'*64)

    def test_paid_other_generation_stale_source_and_expiry_fail_closed(self):
        original=dict(self.value)
        for key,value in (('paid',True),('demo_restart',True),('cutover',True),('generation','132633b8-f4b4-43a3-9c22-88ebb4497117'),
                ('source',{}),('max_cold_starts',17),('expires_at_utc',(datetime.now(timezone.utc)-timedelta(seconds=1)).isoformat())):
            with self.subTest(key=key):
                self.value=dict(original,**{key:value});self.write()
                with self.assertRaises(SerialError):read_permit(self.path)

    def test_child_rejects_different_parent_before_model_import(self):
        startup=ProductWindow(self.path).claim('a'*64)
        with patch('aiu06.serial_product_window.os.getppid',return_value=-1):
            with self.assertRaisesRegex(SerialError,'CASE_BINDING'):verify_product_case(startup['serial_grant_path'],'a'*64)

    def test_wire_constant_matches_frozen_verifier(self):
        from aiu03.retrieval import CONFIG
        self.assertEqual(BASE_CONFIG,CONFIG)

    def test_ram_profile_is_explicit_and_resident_admission_stays_at_four_gib(self):
        from aiu06.bge import resource_gate,BgeError
        resource_gate(3*1024**3,serial=True)
        with self.assertRaises(BgeError):resource_gate(3*1024**3)
        for phase in ('PRE_IMPORTS','PRE_WEIGHTS'):
            with self.assertRaises(BgeError):resource_gate(3*1024**3-1,phase=phase,serial=True)
        with self.assertRaises(BgeError):resource_gate(4*1024**3,serial=1)

    def test_catalog_build_rejects_file_drift_between_cpu_exit_and_bge_exit(self):
        import aiu06.serial_product as product
        version='ff6606a1-720b-4007-bf53-772fd4dd7f10';attempt='20000000-0000-4000-8000-000000000001'
        base=dict(version=version,manifest_sha256='a'*64,job_id='unit')
        @contextmanager
        def owned(*args,**kwargs):
            yield SimpleNamespace(retrieval=lambda *a:dict(base_body=json.dumps(base),ids=['a'],documents=['doc'],files={'base':'before'}),score_values=lambda *a:[1.])
        artifacts=product.SerialArtifacts(None,'UNIT_PASSWORD_NOT_REAL',None)
        with patch.object(product,'serial_turn',owned),patch.object(product,'ARTIFACTS',self.root),patch.object(product,'files',return_value={'base':'after'}):
            with self.assertRaisesRegex(SerialError,'BUILD_FILES_CHANGED'):
                artifacts.build(version,attempt,SimpleNamespace(sha256='a'*64,job_id='unit'),())
        self.assertFalse((self.root/version/attempt/'retrieval-proof-v3.json').exists())

    def test_real_serial_result_wire_validation_keeps_controller_free_of_ml(self):
        # A fresh interpreter catches indirect imports hidden by test fixtures.
        code='''import json,sys
from pathlib import Path
ai=Path(sys.argv[1]);sys.path[:0]=[str(ai/'tmp/aiu-staging/venv/Lib/site-packages'),str(ai/'integration'),str(ai/'tmp/aiu-staging/aiu03/base')]
from aiu04.protocol import encode_result
from aiu06.serial_identity import identity
p=ai.parent/'web-platform/src/test/resources/aiu06/synthetic-search-bge.json'
value=json.loads(p.read_bytes());value['trace']['engine_version']='aiu06-bge-serial-v1'
value['trace']['artifact_identity']['reranker']=identity()
encode_result(value)
assert not any(n in sys.modules for n in ('torch','numpy','sentence_transformers','onnxruntime','chromadb'))
'''
        done=subprocess.run([sys._base_executable,'-I','-B','-c',code,str(AI)],capture_output=True,timeout=20)
        self.assertEqual(done.returncode,0,done.stderr.decode())

    def test_real_windows_audit_envelope_allows_only_exact_owned_child(self):
        from aiu06.serial_runtime import phase_spawn_allowed
        entry=AI/'scripts/aiu06_serial_phase.py';cwd=self.root/'minilm'
        argv=[sys._base_executable,'-I','-S','-B',str(entry.resolve()),'--phase','minilm','--run',str(cwd.resolve())]
        self.assertTrue(phase_spawn_allowed(None,subprocess.list2cmdline(argv),cwd,entry,self.root))
        self.assertFalse(phase_spawn_allowed(None,subprocess.list2cmdline(argv)+' & other',cwd,entry,self.root))
        self.assertFalse(phase_spawn_allowed(None,argv+['--other'],cwd,entry,self.root))
        code='''import sys,time
from pathlib import Path
ai=Path(sys.argv[1]);root=Path(sys.argv[2]);sys.path[:0]=[str(ai/'integration'),str(ai/'tmp/aiu-staging/aiu03/base')]
from aiu06.serial_runtime import PhaseProcess,phase_spawn_allowed
entry=ai/'integration/tests/fixtures/serial_phase.py'
def audit(event,values):
 if event=='subprocess.Popen':
  executable,argv,cwd,_=values
  assert phase_spawn_allowed(executable,argv,cwd,entry,root),'EXPECTED_CHILD_DENIED'
sys.addaudithook(audit)
child=PhaseProcess(entry,'minilm',root/'minilm',time.monotonic()+10,{})
child.close();assert child.closed and child.process.returncode==0
'''
        done=subprocess.run([sys._base_executable,'-I','-B','-c',code,str(AI),str(self.root/'audit')],capture_output=True,timeout=20)
        self.assertEqual(done.returncode,0,done.stderr.decode())
