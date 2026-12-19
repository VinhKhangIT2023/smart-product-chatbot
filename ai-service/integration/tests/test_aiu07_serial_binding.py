"""Serial deployment/model-authority binding with an in-process fake child."""
from pathlib import Path
import time
import unittest
from uuid import uuid4

from aiu04.guard import GuardError
from aiu06.serial_runtime import SerialTurn, SerialError
from aiu06.serial_product import SerialArtifacts, artifact_path, ARTIFACTS, SLOT
from aiu07.deployment import Deployment
from aiu07.model_window import SessionModelWindow
import test_aiu07_authorization as fixtures


class SerialSessionBindingTests(unittest.TestCase):
    def setUp(self):
        self.f = fixtures.SessionAuthorizationTests('test_arbitrary_message_selected_owner_atomic_reserve_dispatch')
        self.f.setUp(); self.addCleanup(self.f.doCleanups)
        self.window = SessionModelWindow(self.f.grant)
        self.events = []

    def factory(self, entry, phase, root, deadline, startup):
        events = self.events
        events.append(('start', phase, dict(startup)))
        class Child:
            pid = 12345
            def call(inner, operation, payload):
                return [1.0] if operation == 'score' else ['fixture-id']
            def close(inner):
                events.append(('reaped', phase))
        result = Child()
        result.phase = phase
        return result

    def turn(self):
        catalog = self.f.manifest['catalog']
        return SerialTurn('fixture-never-executed.py', self.f.root / 'serial-fixture', time.monotonic()+30,
                          dict(password='FIXTURE_NOT_A_SECRET', generation=catalog['version'],
                               proof_sha256=catalog['proof_sha256']), authorize_minilm=self.window,
                          authorize_bge=self.window, phase_factory=self.factory)

    def test_claims_forwarded_before_fake_model_start_and_cpu_reaped_first(self):
        startup = self.turn()
        startup.retrieval('stats', {})
        startup.close()
        self.f.claim()
        turn = self.turn()
        turn.retrieval('rrf', {})
        turn.score_values('fixture query', ['fixture-id'], ['fixture document'])
        turn.close()
        self.assertEqual([row[:2] for row in self.events],
                         [('start','minilm'),('reaped','minilm'),('start','minilm'),
                          ('reaped','minilm'),('start','bge'),('reaped','bge')])
        for event in self.events:
            if event[:2] == ('start','minilm'):
                self.assertIn('session_model_case_path', event[2])
                self.assertIn('session_model_case_sha256', event[2])
        self.assertEqual(self.window.counts, dict(minilm=2,bge=1))

    def test_arbitrary_minilm_authorizer_cannot_start_a_child(self):
        for value in (True, lambda: True):
            with self.assertRaisesRegex(SerialError, 'CONCRETE_WINDOW_REQUIRED'):
                SerialTurn('fixture.py', self.f.root, time.monotonic()+30, {}, authorize_minilm=value,
                           phase_factory=self.factory)
        self.assertEqual(self.events, [])

    def test_target_paths_separate_and_chat_window_cannot_build_catalog(self):
        version, attempt = str(uuid4()), str(uuid4())
        artifacts = SerialArtifacts(None, 'FIXTURE_NOT_REAL', self.window, deployment=Deployment.REHEARSAL)
        self.assertTrue(artifacts._root().is_relative_to(Deployment.REHEARSAL.work_root / 'serial'))
        self.assertEqual(artifact_path(version, attempt), ARTIFACTS/version/attempt)
        self.assertEqual(artifact_path(version, attempt, deployment=Deployment.REHEARSAL),
                         Deployment.REHEARSAL.artifact_root/version/attempt)
        with self.assertRaisesRegex(SerialError, 'MAINTENANCE_REQUIRED'):
            artifacts.build(version, attempt, None, ())
        with self.assertRaisesRegex(SerialError, 'DEPLOYMENT_WINDOW_REQUIRED'):
            SerialArtifacts(None, '', self.window, deployment=Deployment.DEMO)


if __name__ == '__main__':
    unittest.main()
