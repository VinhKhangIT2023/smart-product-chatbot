"""Actual source/JAR static gates with synthetic approval; never a runtime grant.

Fixture files are outside the launchers' private grant roots. Only memory/clock
observations are mocked; the build, source, consumer and driver bytes are read.
"""
from contextlib import redirect_stdout
from datetime import datetime,timedelta,timezone
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from aiu04.guard import GuardError
from aiu06.authorization import sha,read,PRODUCT,AI
from aiu07.authorization import runtime_sources
import aiu07_preflight as preflight


class CommonPreflightTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.root=Path(self.temp.name);self.manifest=self.root/'manifest.json';self.approval=self.root/'approval.json'
        self.m=dict(deployment='DEMO',run_id='synthetic-not-a-grant',
                    source_pins={f.relative_to(PRODUCT).as_posix():sha(f) for f in runtime_sources()})
        self.manifest.write_text(json.dumps(self.m))
        b=read(PRODUCT/'thesis-hub/docs/verification/evidence/2026-10-31-aiu-07/build15.json')
        self.a=dict(approved=True,scope='AIU07_DEMO_V19_MIGRATION',manifest_sha256=sha(self.manifest),
                    approved_at_utc=datetime.now(timezone.utc).isoformat(),build_label='build15',web_jar_sha256=b['sha256'],
                    input_pins={k:dict(path=str(f),sha256=sha(f)) for k,f in dict(
                        driver=PRODUCT/'thesis-hub/scripts/aiu07_candidate_smoke.mjs',
                        consumer=PRODUCT/'web-platform/src/main/resources/aiu06-serial-reranker-config.json',
                        model_manifest=AI/'integration/aiu06/bge-model-files.json').items()})
        p=patch('aiu07.task_memory.check');self.memory=p.start();self.addCleanup(p.stop)

    def run_gate(self):
        self.approval.write_text(json.dumps(self.a))
        args=['fixture','--manifest',str(self.manifest),'--approval',str(self.approval),'--build','build15','--role',getattr(self,'role','migration')]
        with patch.object(sys,'argv',args),redirect_stdout(io.StringIO()) as output:preflight.main()
        return json.loads(output.getvalue())

    def test_actual_candidate_and_sources_match_without_model_imports(self):
        self.assertEqual(self.run_gate()['status'],'STATIC_PREFLIGHT_PASS_NOT_RUNTIME_ACCEPTANCE')
        self.memory.assert_called_once()

    def test_missing_exact_web_hash_is_rejected_before_memory_or_key(self):
        del self.a['web_jar_sha256']
        with self.assertRaisesRegex(GuardError,'EXACT_JAR_APPROVAL'):self.run_gate()
        self.memory.assert_not_called()

    def test_scope_or_manifest_digest_cannot_be_borrowed(self):
        for field,value in (('scope','AIU07_SELECTED_CONVERSATION'),('manifest_sha256','0'*64)):
            original=self.a[field];self.a[field]=value
            with self.subTest(field=field),self.assertRaises(GuardError):self.run_gate()
            self.a[field]=original

    def test_consumer_or_driver_input_drift_is_refused(self):
        for field in ('driver','consumer','model_manifest'):
            original=self.a['input_pins'][field]['sha256'];self.a['input_pins'][field]['sha256']='0'*64
            with self.subTest(field=field),self.assertRaisesRegex(GuardError,'INPUT_CHANGED'):self.run_gate()
            self.a['input_pins'][field]['sha256']=original

    def test_source_set_drift_is_refused(self):
        self.m['source_pins'].pop(next(iter(self.m['source_pins'])))
        self.manifest.write_text(json.dumps(self.m));self.a['manifest_sha256']=sha(self.manifest)
        with self.assertRaisesRegex(GuardError,'SOURCE_SET_CHANGED'):self.run_gate()

    def test_old_approval_cannot_activate_a_new_start(self):
        self.a['approved_at_utc']=(datetime.now(timezone.utc)-timedelta(minutes=11)).isoformat()
        with self.assertRaisesRegex(GuardError,'APPROVAL_STALE'):self.run_gate()

    def maintenance_packet(self):
        from aiu07.maintenance_window import CAPS
        self.role='maintenance';folder=self.root/'gate';folder.mkdir()
        self.manifest=folder/'manifest.json';self.approval=folder/'approval.json'
        self.m=dict(schema='aiu07-reuse-maintenance-v1',run_id='gate',deployment='DEMO',source_pins=self.m['source_pins'],
                    parent=dict(version='0f52416d-afa6-4203-a59d-1e4b046530c9',proof_sha256='9e6786f51175d6a64cca928e17e9a349fd968a2d0330f5688094249ebe9140f7'),
                    successor='bbbedd55-d897-44f1-a584-25b4a9e693d2',window_seconds=1800,caps=CAPS)
        self.m['retry']=dict(failed_attempt='34907d20-3eda-489a-88f1-acb5d3801d9b',attempts=1)
        self.manifest.write_text(json.dumps(self.m))
        self.a.update(scope='AIU07_REUSE_ONLY_MAINTENANCE',manifest_sha256=sha(self.manifest),
                      parent_proof_path=str(AI/'tmp/aiu07/targets/demo/artifacts/0f52416d-afa6-4203-a59d-1e4b046530c9/af686694-342c-4f2f-958a-f2f5d10a0e3d/retrieval-proof-v3.json'))

    def test_actual_reuse_maintenance_static_gate_checks_exact_scope_and_parent_without_activation(self):
        self.maintenance_packet()
        with patch('aiu07.maintenance_window.ROOT',self.root):
            self.assertEqual(self.run_gate()['status'],'STATIC_PREFLIGHT_PASS_NOT_RUNTIME_ACCEPTANCE')
        self.assertFalse(self.manifest.with_name('activation.json').exists())

    def test_maintenance_policies_cannot_borrow_each_others_scope(self):
        self.maintenance_packet()
        for schema,scope in (('aiu07-reuse-maintenance-v1','AIU07_FRESH_MAINTENANCE'),
                             ('aiu07-fresh-maintenance-v1','AIU07_REUSE_ONLY_MAINTENANCE')):
            self.m['schema']=schema;self.manifest.write_text(json.dumps(self.m));self.a.update(scope=scope,manifest_sha256=sha(self.manifest))
            with self.subTest(schema=schema),self.assertRaisesRegex(GuardError,'ROLE_APPROVAL_CHANGED'):self.run_gate()



