"""Finite model authority fixtures. No child processes or model imports."""
from datetime import datetime, timedelta
import json
import os
from pathlib import Path
import unittest
from unittest.mock import patch

from aiu04.guard import GuardError
from aiu07 import model_window as models
import test_aiu07_authorization as fixtures


class SessionModelTests(unittest.TestCase):
    def setUp(self):
        self.f = fixtures.SessionAuthorizationTests('test_arbitrary_message_selected_owner_atomic_reserve_dispatch')
        self.f.setUp(); self.addCleanup(self.f.doCleanups)
        self.window = models.SessionModelWindow(self.f.grant)
        self.catalog = self.f.manifest['catalog']

    def minilm(self):
        return self.window.claim_minilm(self.catalog['version'], self.catalog['proof_sha256'])

    def child(self, case, phase):
        # Simulate the child's parent and wall clock; do not spawn a child.
        with patch.object(models.os, 'getppid', return_value=os.getpid()), patch.object(models, 'datetime', wraps=datetime) as clock:
            clock.now.return_value = self.f.f.now
            return models.verify_session_case(case['serial_grant_path'], case['serial_case_sha256'], phase)

    def test_four_minilm_three_bge_and_one_per_paid_turn(self):
        self.minilm()  # Startup proof readback.
        for i in range(3):
            tid, revision, _ = self.f.claim('fixture model turn ' + str(i))
            self.minilm()
            self.window.claim('a' * 64)
            if i == 0:
                with self.assertRaisesRegex(GuardError, 'PHASE_ALREADY_USED'):
                    self.window.claim('b' * 64)
            self.f.store.finish(self.f.sid, self.f.binding, tid, revision, outcome='REJECTED')
            self.f.grant.clear_turn()
        self.assertEqual(self.window.counts, dict(minilm=4, bge=3))
        with self.assertRaisesRegex(GuardError, 'COLD_CAP'):
            self.minilm()
        with self.assertRaisesRegex(GuardError, 'COLD_CAP'):
            self.window.claim('a' * 64)
        self.assertTrue(self.window.available())  # Reading/free web is still possible.

    def test_no_bge_probe_or_second_startup_without_selected_paid_turn(self):
        with self.assertRaisesRegex(GuardError, 'TURN_SCOPE_REQUIRED'):
            self.window.claim('a' * 64)
        self.minilm()
        with self.assertRaisesRegex(GuardError, 'TURN_SCOPE_REQUIRED'):
            self.minilm()
        self.assertEqual(self.window.counts, dict(minilm=1, bge=0))

    def test_same_session_clock_no_reactivation_after_expiry(self):
        self.assertEqual(json.loads(self.window.activation.read_bytes())['expires_at'],
                         self.f.grant.expires.isoformat())
        with self.assertRaises(FileExistsError):
            models.SessionModelWindow(self.f.grant)
        self.f.f.now += timedelta(seconds=1800)
        self.assertFalse(self.window.available())
        with self.assertRaisesRegex(GuardError, 'WINDOW_CLOSED'):
            self.minilm()

    def test_child_checks_parent_scope_and_consumes_case_once(self):
        case = self.minilm()
        until, deployment = self.child(case, 'minilm')
        self.assertEqual((until, deployment), (self.f.grant.expires, 'REHEARSAL'))
        with self.assertRaises(FileExistsError):
            self.child(case, 'minilm')
        self.assertTrue(Path(case['serial_grant_path']).with_suffix('.claimed').exists())

    def test_child_wrong_phase_or_message_case_rejected_before_claim(self):
        case = self.minilm()
        with self.assertRaisesRegex(GuardError, 'CASE_BINDING_INVALID'):
            self.child(case, 'bge')
        wrong = dict(case, serial_case_sha256='0' * 64)
        with self.assertRaisesRegex(GuardError, 'CASE_BINDING_INVALID'):
            self.child(wrong, 'minilm')
        self.assertFalse(Path(case['serial_grant_path']).with_suffix('.claimed').exists())

    def test_completed_or_rejected_context_cannot_start_new_child(self):
        self.minilm()
        tid, revision, _ = self.f.claim()
        case = self.window.claim('a' * 64)
        self.f.store.finish(self.f.sid, self.f.binding, tid, revision, outcome='REJECTED')
        with self.assertRaisesRegex(GuardError, 'TURN_NOT_CLAIMED'):
            self.child(case, 'bge')

    def test_permit_or_claim_edits_never_refill_budget(self):
        case = self.minilm()
        path = Path(case['serial_grant_path'])
        path.write_bytes(path.read_bytes() + b' ')
        self.assertFalse(self.window.available())
        with self.assertRaisesRegex(GuardError, 'CLAIMS_CHANGED'):
            self.minilm()

    def test_caps_deployment_and_source_cannot_be_widened(self):
        original = self.f.model_permit
        for changes in (dict(max_bge_starts=4), dict(max_minilm_starts=5),
                        dict(max_minilm_starts=4.0), dict(auto_renew=True),
                        dict(deployment='DEMO'), dict(source_pins={})):
            Path(self.window.path).write_text(json.dumps(dict(original, **changes)), encoding='utf-8')
            with self.subTest(changes=changes), self.assertRaisesRegex(GuardError, 'MODEL_SCOPE_INVALID'):
                models.read_model_permit(self.window.path, self.f.manifest, self.f.grant.manifest_sha)


if __name__ == '__main__':
    unittest.main()
