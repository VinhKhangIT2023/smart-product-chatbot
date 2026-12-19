"""No SQL/model fixtures for one-use maintenance authority and fail-closed phases."""
from datetime import datetime,timedelta,timezone
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4

from aiu07 import maintenance_window as mw
from aiu06.serial_runtime import SerialError
from aiu06 import authorization as auth


class MaintenanceTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();self.addCleanup(self.tmp.cleanup)
        self.root=Path(self.tmp.name)/'maintenance'
        self.folder=self.root/'fixture';self.folder.mkdir(parents=True)
        self.path=self.folder/'manifest.json'
        self.parent=str(uuid4());self.child=str(uuid4())
        self.manifest=dict(schema='aiu07-fresh-maintenance-v1',run_id='fixture',deployment='REHEARSAL',
                           source_pins={},parent=dict(version=self.parent,proof_sha256='a'*64),
                           successor=self.child,window_seconds=1800,caps=mw.CAPS)
        self.path.write_text(json.dumps(self.manifest))
        (self.folder/'approval.json').write_text(json.dumps(dict(approved=True,scope='AIU07_FRESH_MAINTENANCE',manifest_sha256=auth.sha(self.path),approved_at_utc=datetime.now(timezone.utc).isoformat())))
        for p in (patch.object(mw,'ROOT',self.root),patch('aiu07.authorization.runtime_sources',return_value=set())):
            p.start();self.addCleanup(p.stop)

    def window(self):return mw.MaintenanceWindow(self.path)

    def test_once_only_no_renewal_and_finite_sequential_phase_caps(self):
        w=self.window()
        with self.assertRaises(FileExistsError):self.window()
        with self.assertRaisesRegex(SerialError,'PHASE_ORDER'):
            w.claim_phase('bge','attest',self.child,'b'*64)
        a=w.claim_phase('minilm','verify-parent',self.parent,'a'*64)
        with self.assertRaisesRegex(SerialError,'PHASE_ORDER'):
            w.claim_phase('minilm','verify-parent',self.parent,'a'*64)
        w.claim_phase('minilm','build-fresh',self.child)
        w.claim_phase('bge','attest',self.child,'b'*64)
        with self.assertRaisesRegex(SerialError,'MODEL_CAP'):
            w.claim_phase('minilm','build-fresh',self.child)
        with patch.object(mw.os,'getppid',return_value=os.getpid()):
            until,deployment=mw.verify_case(a,'minilm','verify-parent',self.parent,'a'*64)
            self.assertEqual(deployment.name,'REHEARSAL')
            with self.assertRaises(FileExistsError):
                mw.verify_case(a,'minilm','verify-parent',self.parent,'a'*64)

    def test_expiry_or_changed_claims_do_not_restore_capacity(self):
        w=self.window();a=Path(w.claim_phase('minilm','verify-parent',self.parent,'a'*64))
        a.write_text('{}')
        with self.assertRaisesRegex(SerialError,'AUTHORITY_CHANGED'):w.guard()
        self.assertEqual(w.counts['minilm'],1)
        w.deadline=0
        with self.assertRaisesRegex(SerialError,'WINDOW_CLOSED'):w.guard()

    def test_deployment_change_needs_new_exact_approval_before_activation(self):
        self.manifest['deployment']='DEMO';self.path.write_text(json.dumps(self.manifest))
        with self.assertRaisesRegex(SerialError,'EXACT_APPROVAL'):self.window()
        self.assertFalse((self.folder/'activation.json').exists())
        self.manifest['deployment']='REHEARSAL';self.path.write_text(json.dumps(self.manifest))
        (self.folder/'approval.json').write_text('{}')
        with self.assertRaisesRegex(SerialError,'EXACT_APPROVAL'):self.window()

    def test_explicit_demo_packet_keeps_child_on_demo_target(self):
        self.manifest['deployment']='DEMO';self.path.write_text(json.dumps(self.manifest))
        a=self.folder/'approval.json';approval=json.loads(a.read_text())
        approval['manifest_sha256']=auth.sha(self.path);a.write_text(json.dumps(approval))
        # Aggregate-memory evidence is tested separately; this fixture isolates target propagation.
        with patch('aiu07.task_memory.check') as memory:
            w=self.window();case=w.claim_phase('minilm','verify-parent',self.parent,'a'*64)
            with patch.object(mw.os,'getppid',return_value=os.getpid()):
                _,deployment=mw.verify_case(case,'minilm','verify-parent',self.parent,'a'*64)
            self.assertGreaterEqual(memory.call_count,3)
        self.assertEqual(deployment.name,'DEMO')
        self.assertEqual(w.counts,dict(minilm=1,bge=0))

    def test_unknown_deployment_cannot_activate(self):
        self.manifest['deployment']='STAGING';self.path.write_text(json.dumps(self.manifest))
        with self.assertRaisesRegex(SerialError,'PACKET_SCOPE'):self.window()
        self.assertFalse((self.folder/'activation.json').exists())

    def test_child_wrong_case_does_not_consume_marker(self):
        w=self.window();a=Path(w.claim_phase('minilm','verify-parent',self.parent,'a'*64))
        with patch.object(mw.os,'getppid',return_value=os.getpid()):
            with self.assertRaisesRegex(SerialError,'CASE_BINDING'):
                mw.verify_case(a,'minilm','build-fresh',self.child,None)
        self.assertFalse(a.with_suffix('.claimed').exists())

    def test_operator_stop_blocks_next_phase_and_unstarted_child_without_retry(self):
        w=self.window();a=w.claim_phase('minilm','verify-parent',self.parent,'a'*64)
        (self.folder/'stop.request').touch()
        with self.assertRaisesRegex(SerialError,'OPERATOR_STOP'):w.claim_phase('minilm','build-fresh',self.child)
        with self.assertRaisesRegex(SerialError,'OPERATOR_STOP'):
            mw.verify_case(a,'minilm','verify-parent',self.parent,'a'*64)
        self.assertEqual(w.counts,dict(minilm=1,bge=0))

    def reuse_packet(self):
        self.manifest['schema']='aiu07-reuse-maintenance-v1';self.path.write_text(json.dumps(self.manifest))
        self.manifest['retry']=dict(failed_attempt=str(uuid4()),attempts=1);self.path.write_text(json.dumps(self.manifest))
        p=self.folder/'approval.json';a=json.loads(p.read_text())
        a.update(scope='AIU07_REUSE_ONLY_MAINTENANCE',manifest_sha256=auth.sha(self.path));p.write_text(json.dumps(a))

    def test_reuse_policy_cannot_borrow_fresh_scope(self):
        self.reuse_packet();p=self.folder/'approval.json';a=json.loads(p.read_text())
        a['scope']='AIU07_FRESH_MAINTENANCE';p.write_text(json.dumps(a))
        with self.assertRaisesRegex(SerialError,'EXACT_APPROVAL'):self.window()
        self.assertFalse((self.folder/'activation.json').exists())

    def test_reuse_window_refuses_fresh_operation_and_keeps_the_same_caps(self):
        self.reuse_packet();w=self.window();w.claim_phase('minilm','verify-parent',self.parent,'a'*64)
        with self.assertRaisesRegex(SerialError,'PHASE_ORDER'):w.claim_phase('minilm','build-fresh',self.child)
        self.assertEqual(w.counts['minilm'],1)
        case=w.claim_phase('minilm','build-reuse',self.child)
        with patch.object(mw.os,'getppid',return_value=os.getpid()):
            mw.verify_case(case,'minilm','build-reuse',self.child,None)
            with self.assertRaises(FileExistsError):mw.verify_case(case,'minilm','build-reuse',self.child,None)
        w.claim_phase('bge','attest',self.child,'b'*64)
        with self.assertRaisesRegex(SerialError,'MODEL_CAP'):w.claim_phase('minilm','build-reuse',self.child)

    def test_fresh_window_cannot_dispatch_reuse_without_new_exact_packet(self):
        w=self.window();w.claim_phase('minilm','verify-parent',self.parent,'a'*64)
        with self.assertRaisesRegex(SerialError,'PHASE_ORDER'):w.claim_phase('minilm','build-reuse',self.child)
        self.assertEqual(w.counts['minilm'],1)
