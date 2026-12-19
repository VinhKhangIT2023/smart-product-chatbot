"""Evidence fences with synthetic process receipts/publication, no live DB/model."""
from copy import deepcopy
from datetime import datetime, timezone
import hashlib
import json
import os
from types import SimpleNamespace
import unittest
from unittest.mock import patch, PropertyMock

from aiu04.guard import GuardError
from aiu07 import deployment
from aiu07.deployment import Deployment
from aiu07.runtime_evidence import SessionRuntimeEvidence, CHAT_WORKER_FLAGS, publication_pin
from aiu07.model_window import SessionModelWindow
from aiu07 import model_window as models
import test_aiu07_authorization as fixtures

VERIFY = SessionRuntimeEvidence.verify


class SessionEvidenceTests(unittest.TestCase):
    def setUp(self):
        self.f = fixtures.SessionAuthorizationTests('test_arbitrary_message_selected_owner_atomic_reserve_dispatch')
        self.f.setUp(); self.addCleanup(self.f.doCleanups)
        self.m = deepcopy(self.f.manifest)
        # Keep fixture paths below Win32 MAX_PATH; production target roots are
        # already short and remain unchanged.
        patcher = patch.object(Deployment, 'artifact_root', new_callable=PropertyMock,
                              return_value=self.f.root / 'a')
        patcher.start(); self.addCleanup(patcher.stop)
        self.proof = Deployment.REHEARSAL.artifact_root / self.m['catalog']['version'] / self.m['catalog']['attempt'] / 'retrieval-proof-v3.json'
        self.proof.parent.mkdir(parents=True)
        self.proof.write_bytes(b'fixture-proof-only')
        self.m['catalog']['proof_path'] = str(self.proof)
        self.m['catalog']['proof_sha256'] = hashlib.sha256(self.proof.read_bytes()).hexdigest()
        self.f.path.write_text(json.dumps(self.m), encoding='utf-8')
        self.sha = hashlib.sha256(self.f.path.read_bytes()).hexdigest()
        self.pin = publication_pin(self.m['catalog'])
        pid = os.getpid()
        self.ai = dict(pid=pid, role='engine', paid=True, started_at_utc='fixture-only', manifest_sha256=self.sha)
        self.web = dict(pid=pid, started_at_utc='fixture-only', manifest_sha256=self.sha,
                        artifact=self.m['files']['web_jar']['path'], sha256=self.m['files']['web_jar']['sha256'],
                        mode='GUARDED_SHARED_LEDGER', composition='BGE_SERIAL_LIVE',
                        session_phase='PINNED_CHAT', worker_flags=dict(CHAT_WORKER_FLAGS))
        for role, value in (('ai', self.ai), ('web', self.web)):
            path = self.f.root / (role + '-runtime.json')
            path.write_text(json.dumps(value), encoding='utf-8')
            self.m['runtime_receipts'][role] = str(path)
        # Re-pin the fixture manifest after selecting fixture receipt paths.
        self.f.path.write_text(json.dumps(self.m), encoding='utf-8')
        self.sha = hashlib.sha256(self.f.path.read_bytes()).hexdigest()
        self.ai['manifest_sha256'] = self.web['manifest_sha256'] = self.sha
        self.save_web()
        (self.f.root / 'ai-runtime.json').write_text(json.dumps(self.ai), encoding='utf-8')
        self.e = object.__new__(SessionRuntimeEvidence)
        self.e.manifest = self.m
        self.e.deployment = Deployment.REHEARSAL
        self.e.control = SimpleNamespace(pointer=lambda: dict(active_version=self.pin.generation,
                                                             manifest_sha256=self.pin.manifest_sha256,
                                                             revision=self.pin.ai_revision))
        window = object.__new__(SessionModelWindow)
        window.path = __import__('pathlib').Path(self.m['serial_model_permit'])
        self.e.product = SimpleNamespace(artifacts=SimpleNamespace(deployment=Deployment.REHEARSAL,
                            window=window),
                            identity=dict(reranker=self.m['bge_identity']), ready=lambda: True)
        self.e.budget = self.f.budget
        # Model permit behavior has its own fixture suite. These cases isolate
        # native/source/publication/phase fences, with no real model authority.
        patcher = patch.object(models, 'read_model_permit', return_value=(window.path, {}))
        patcher.start(); self.addCleanup(patcher.stop)
        patcher = patch.object(self.e, '_read_publication', return_value=(self.pin, self.proof.read_bytes()))
        patcher.start(); self.addCleanup(patcher.stop)
        for name, value in (('process_time', lambda _: 1234), ('iso_process_time', lambda _: 1234),
                            ('python_processes', lambda: {pid: 0})):
            patcher = patch.object(fixtures.session.legacy, name, value)
            patcher.start(); self.addCleanup(patcher.stop)
        # FX/session fixtures already use a fixed clock; evidence must use it
        # too, rather than expiring when the workstation date advances.
        fixture = self.f.f
        class FixtureDateTime(datetime):
            @classmethod
            def now(cls, tz=None):
                return fixture.now.astimezone(tz) if tz else fixture.now.replace(tzinfo=None)
        patcher = patch('aiu07.runtime_evidence.datetime', FixtureDateTime)
        patcher.start(); self.addCleanup(patcher.stop)

    def save_web(self):
        (self.f.root / 'web-runtime.json').write_text(json.dumps(self.web), encoding='utf-8')

    def test_pinned_chat_receipts_publication_source_and_model_paths(self):
        VERIFY(self.e, need_web=True)

    def test_demo_admission_after_web_start_verifies_its_exact_callback(self):
        self.e.deployment=Deployment.DEMO
        bridge=999998
        def callback(approval,web,*,require_running):
            return {bridge} if require_running else set()
        with patch('aiu07.callback_evidence.callback_callers',side_effect=callback) as checked, \
                patch.object(fixtures.session.legacy,'python_processes',return_value={os.getpid():0,bridge:1}):
            self.e._verify(need_web=False,need_product=False)
            self.assertTrue(checked.call_args.kwargs['require_running'])
            self.assertEqual(checked.call_args.args[1],self.web)

    def test_demo_startup_without_web_receipt_does_not_adopt_a_callback(self):
        self.e.deployment=Deployment.DEMO
        (self.f.root/'web-runtime.json').unlink()
        with patch('aiu07.callback_evidence.callback_callers',return_value=set()) as checked:
            self.e._verify(need_web=False,need_product=False)
            self.assertFalse(checked.call_args.kwargs['require_running'])
            self.assertIsNone(checked.call_args.args[1])

    def test_demo_admission_still_rejects_unknown_python_or_changed_web(self):
        self.e.deployment=Deployment.DEMO
        with patch('aiu07.callback_evidence.callback_callers',return_value={999998}), \
                patch.object(fixtures.session.legacy,'python_processes',return_value={os.getpid():0,999998:1,999999:1}):
            with self.assertRaisesRegex(GuardError,'UNREVIEWED_PYTHON_CALLER'):
                self.e._verify(need_web=False,need_product=False)
        self.web['manifest_sha256']='0'*64;self.save_web()
        with patch('aiu07.callback_evidence.callback_callers',return_value=set()):
            with self.assertRaisesRegex(GuardError,'RUNTIME_MANIFEST_CHANGED'):
                self.e._verify(need_web=False,need_product=False)

    def test_expired_fx_is_rejected_with_the_same_fixture_clock(self):
        self.f.f.now = datetime.fromisoformat(self.m['catalog']['fx_valid_until']).astimezone(timezone.utc)
        with self.assertRaisesRegex(GuardError, 'SESSION_FX_EXPIRED_OR_TOO_SHORT'):
            VERIFY(self.e, need_web=True)

    def test_workers_or_wrong_composition_cannot_enter_pinned_chat(self):
        original = deepcopy(self.web)
        for changes in (dict(session_phase='MAINTENANCE'), dict(composition='BGE_SYNTHETIC'),
                        dict(worker_flags=dict(CHAT_WORKER_FLAGS, **{'thesis.fx.fetch-enabled': True})),
                        dict(worker_flags=dict(CHAT_WORKER_FLAGS, **{'thesis.fx.fetch-enabled': 0}))):
            self.web = dict(original, **changes); self.save_web()
            with self.subTest(changes=changes), self.assertRaisesRegex(GuardError, 'ARTIFACT_OR_PHASE_CHANGED'):
                VERIFY(self.e, need_web=True)

    def test_unreviewed_caller_or_reused_pid_rejected(self):
        with patch.object(fixtures.session.legacy, 'python_processes', return_value={os.getpid(): 0, 999999: 0}):
            with self.assertRaisesRegex(GuardError, 'UNREVIEWED_PYTHON_CALLER'):
                VERIFY(self.e, need_web=True)
        with patch.object(fixtures.session.legacy, 'process_time', return_value=5678):
            with self.assertRaisesRegex(GuardError, 'RUNTIME_PROCESS_CHANGED'):
                VERIFY(self.e, need_web=True)

    def test_changed_physical_proof_or_deployment_rejected(self):
        original = self.proof.read_bytes()
        self.proof.write_bytes(original + b' ')
        with self.assertRaisesRegex(GuardError, 'PROOF_CHANGED'):
            VERIFY(self.e, need_web=True)
        self.proof.write_bytes(original)
        self.e.product.artifacts.deployment = Deployment.DEMO
        with self.assertRaisesRegex(GuardError, 'DEPLOYMENT_NOT_READY'):
            VERIFY(self.e, need_web=True)

    def test_source_pin_or_sql_pointer_drift_rejected(self):
        self.e.control.pointer = lambda: dict(active_version=self.pin.generation,
                                              manifest_sha256=self.pin.manifest_sha256, revision=999)
        with self.assertRaisesRegex(GuardError, 'CATALOG_CHANGED'):
            VERIFY(self.e, need_web=True)
        self.m['source_pins'].pop(next(iter(self.m['source_pins'])))
        with self.assertRaisesRegex(GuardError, 'SOURCE_SET_CHANGED'):
            VERIFY(self.e, need_web=True)

    def test_arbitrary_runtime_objects_cannot_construct_real_evidence(self):
        with self.assertRaisesRegex(GuardError, 'CONCRETE_RUNTIME_REQUIRED'):
            SessionRuntimeEvidence(self.m, SimpleNamespace(), SimpleNamespace(), web_password='', ai_password='')


if __name__ == '__main__':
    unittest.main()
