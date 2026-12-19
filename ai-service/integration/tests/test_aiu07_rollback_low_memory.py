"""Offline ordering and fail-closed cleanup, without spawning model processes."""
import importlib.util
import hashlib
import json
from pathlib import Path
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch

AI=Path(__file__).resolve().parents[2]
spec=importlib.util.spec_from_file_location('rollback_entry',AI/'scripts/aiu07_legacy_serve.py')
entry=importlib.util.module_from_spec(spec);spec.loader.exec_module(entry)
FILES={'fixture.bin':'a'*64}


class LowMemoryRollbackTests(unittest.TestCase):
    def fixture(self, exit_code=0, reap_error=False):
        tmp=tempfile.TemporaryDirectory();self.addCleanup(tmp.cleanup);root=Path(tmp.name)
        case=root/'minilm-verify.json';case.write_text('{}');case.with_suffix('.consumed').write_text(json.dumps(dict(pid=123,case_sha256=hashlib.sha256(case.read_bytes()).hexdigest())))
        worker=root/'worker';worker.mkdir();(worker/'exit.json').write_text(json.dumps(dict(pid=123,memory={'peak_pagefile_bytes':2*1024**3})))
        authority=SimpleNamespace(deadline=time.monotonic()+100,sha='a'*64,claim_minilm=lambda phase:str(case))
        deployment=SimpleNamespace(work_root=root)
        class FakeTurn:
            def __init__(inner,*args,**kwargs):
                inner.child=SimpleNamespace(pid=123,root=worker,closed=False,process=SimpleNamespace(returncode=None))
                inner.child.process.poll=lambda:inner.original.process.returncode
                inner.events=[dict(event='STARTED',phase='minilm',pid=123)]
                inner.original=inner.child
            def retrieval(inner,operation,payload):
                if operation=='build_result':return dict(parent_verified=True,files=FILES)
                return dict(memory={'peak_pagefile_bytes':2*1024**3},minimum_available_bytes=2*1024**3)
            def close(inner):
                if reap_error:raise RuntimeError('fixture reap uncertain')
                inner.original.closed=True;inner.original.process.returncode=exit_code
                inner.events.append(dict(event='REAPED',phase='minilm',pid=123));inner.child=None
        return root,case,authority,deployment,FakeTurn

    def test_success_witness_requires_confirmed_exit(self):
        root,case,authority,deployment,factory=self.fixture()
        with patch('aiu06.serial_runtime.SerialTurn',factory):
            witness=entry.verify_in_child(authority,deployment,'fixture-password','version','proof',FILES)
        self.assertTrue(witness['reaped']);self.assertEqual(witness['exit_code'],0)
        self.assertEqual(witness['events'][-1]['event'],'REAPED')
        self.assertNotIn('fixture-password',json.dumps(witness))

    def test_nonzero_reaped_exit_keeps_raw_code_after_full_completion(self):
        root,case,authority,deployment,factory=self.fixture(exit_code=1)
        with patch('aiu06.serial_runtime.SerialTurn',factory):
            witness=entry.verify_in_child(authority,deployment,'fixture','version','proof',FILES)
        self.assertTrue(witness['verification_complete']);self.assertEqual(witness['exit_code'],1)

    def test_stats_alone_cannot_replace_full_verification(self):
        root,case,authority,deployment,factory=self.fixture(exit_code=1)
        class StatsOnly(factory):
            def retrieval(inner,operation,payload):
                return dict(memory={'peak_pagefile_bytes':2*1024**3},minimum_available_bytes=2*1024**3)
        with patch('aiu06.serial_runtime.SerialTurn',StatsOnly),self.assertRaisesRegex(RuntimeError,'FULL_VERIFICATION'):
            entry.verify_in_child(authority,deployment,'fixture','version','proof',FILES)

    def test_abort_or_missing_completion_cannot_be_accepted(self):
        for abort in (False,True):
            root,case,authority,deployment,factory=self.fixture(exit_code=1)
            if abort:(root/'worker/abort.json').write_text('{}')
            else:(root/'worker/exit.json').unlink()
            with patch('aiu06.serial_runtime.SerialTurn',factory),self.assertRaisesRegex(RuntimeError,'COMPLETION_REQUIRED'):
                entry.verify_in_child(authority,deployment,'fixture','version','proof',FILES)

    def test_uncertain_reap_blocks_capacity(self):
        root,case,authority,deployment,factory=self.fixture(reap_error=True)
        with patch('aiu06.serial_runtime.SerialTurn',factory),patch('aiu06.serial_product.SLOT',root/'capacity.lock'):
            with self.assertRaisesRegex(RuntimeError,'reap uncertain'):
                entry.verify_in_child(authority,deployment,'fixture','version','proof',FILES)
        marker=json.loads((root/'capacity.lock.blocked').read_text())
        self.assertEqual(marker['pid'],123)

    def test_no_child_admission_marker_cannot_certify(self):
        root,case,authority,deployment,factory=self.fixture();case.with_suffix('.consumed').unlink()
        with patch('aiu06.serial_runtime.SerialTurn',factory),self.assertRaisesRegex(RuntimeError,'NOT_CONSUMED'):
            entry.verify_in_child(authority,deployment,'fixture','version','proof',FILES)

    def test_resource_receipt_distinguishes_host_and_process(self):
        gib=1024**3
        sample=entry.resource_sample('verification',gib,dict(peak_pagefile_bytes=512*1024**2+1),
                                     process_cap_bytes=512*1024**2)
        self.assertEqual(sample['reasons'],['PROCESS_PEAK_COMMIT_ABOVE_CAP'])
        sample=entry.resource_sample('serving',gib-1,dict(peak_pagefile_bytes=3*gib))
        self.assertEqual(sample['reasons'],['HOST_AVAILABLE_BELOW_FLOOR'])

    def test_missing_metric_is_not_zero_or_pass(self):
        with self.assertRaises(KeyError):entry.resource_sample('serving',5_000_000_000,{})

    def test_constructor_uncertain_child_is_not_lost(self):
        root,case,authority,deployment,factory=self.fixture()
        class StartFailure(factory):
            def retrieval(inner,*args):
                inner.child=None
                error=RuntimeError('fixture startup ownership uncertain');error.owned_pid=456
                raise error
            def close(inner):pass
        with patch('aiu06.serial_runtime.SerialTurn',StartFailure),patch('aiu06.serial_product.SLOT',root/'capacity.lock'):
            with self.assertRaisesRegex(RuntimeError,'ownership uncertain'):
                entry.verify_in_child(authority,deployment,'fixture','version','proof',FILES)
        self.assertEqual(json.loads((root/'capacity.lock.blocked').read_text())['pid'],456)

    def test_real_owned_slow_teardown_reaped_without_model_or_false_exit_zero(self):
        tmp=tempfile.TemporaryDirectory();self.addCleanup(tmp.cleanup);root=Path(tmp.name)
        case=root/'case.json';case.write_text('{}')
        worker=root/'synthetic_worker.py'
        worker.write_text('''import hashlib,json,os,sys,time
from pathlib import Path
phase=sys.argv[sys.argv.index('--phase')+1];run=Path(sys.argv[sys.argv.index('--run')+1])
for line in sys.stdin:
 r=json.loads(line);operation=r['operation']
 if operation=='start':
  case=Path(r['payload']['rollback_model_case_path'])
  case.with_suffix('.consumed').write_text(json.dumps(dict(pid=os.getpid(),case_sha256=hashlib.sha256(case.read_bytes()).hexdigest())))
  value=dict(status='READY_BASE_ONLY')
 elif operation=='build_result':value=dict(parent_verified=True,files={'fixture.bin':'a'*64})
 elif operation=='stats':value=dict(memory={'peak_pagefile_bytes':1000000},minimum_available_bytes=2000000000)
 else:raise RuntimeError('FIXTURE_OPERATION')
 print(json.dumps(dict(nonce=r['nonce'],sequence=r['sequence'],phase=phase,ok=True,payload=value)),flush=True)
(run/'exit.json').write_text(json.dumps(dict(pid=os.getpid(),memory={'peak_pagefile_bytes':1000000})))
time.sleep(5) # Simulate native-library teardown longer than the real close() EOF wait.
''',encoding='utf-8')
        authority=SimpleNamespace(deadline=time.monotonic()+30,sha='a'*64,claim_minilm=lambda phase:str(case))
        deployment=SimpleNamespace(work_root=root)
        with patch('aiu06.serial_product.ENTRY',worker),patch('aiu06.serial_product.SLOT',root/'capacity.lock'):
            witness=entry.verify_in_child(authority,deployment,'SYNTHETIC_NOT_A_SECRET','version','proof',FILES)
        self.assertTrue(witness['reaped'] and witness['verification_complete'])
        self.assertNotEqual(witness['exit_code'],0)
        self.assertFalse((root/'capacity.lock.blocked').exists())


if __name__=='__main__':unittest.main()
