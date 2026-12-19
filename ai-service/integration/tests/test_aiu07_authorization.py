"""AIU07 authority tests: isolated context/ledger/receipts, runtime evidence mocked.

No real DB, provider, keys, models, grants or launchers are touched. Concrete
runtime evidence is tested separately; bypassing it here is fixture-local.
"""
from copy import deepcopy
from contextlib import contextmanager
from datetime import timedelta
import hashlib
import json
from pathlib import Path
import unittest
from unittest.mock import patch, PropertyMock
from uuid import uuid4

from aiu04.context import Binding, ContextStore
from aiu04.guard import CallSpec, GuardError
from aiu04.needs import empty_state
from aiu04.provider import CEILINGS, INPUT_BYTES
from aiu04.shared_accounting import SharedBudget
from aiu06.serial_identity import identity
from aiu07 import authorization as session
from aiu07 import model_window as models
from aiu07.deployment import Deployment
from aiu07.runtime_evidence import SessionRuntimeEvidence
from aiu07.session_policy import PUBLICATION_MODE
import test_aiu06_authorization as fixture
import test_aiu04_engine as engine_fixture


class SessionAuthorizationTests(unittest.TestCase):
    def setUp(self):
        self.f = fixture.AuthorizationTests('test_exact_window_atomic_reservation_dispatch_and_no_http_replay')
        self.f.setUp()
        self.addCleanup(self.f.doCleanups)
        self.root = self.f.root.parent / 'session01'
        self.root.mkdir()
        patcher = patch.object(Deployment, 'context_path', new_callable=PropertyMock,
                               return_value=self.root.parent / 'persistent-context.sqlite')
        patcher.start(); self.addCleanup(patcher.stop)
        patcher = patch.object(models, 'MODEL_ROOT', self.root.parent / 'models')
        patcher.start(); self.addCleanup(patcher.stop)
        self.store = ContextStore(Deployment.REHEARSAL.context_path, create=True, turn_lease_seconds=480)
        self.binding = Binding('fixture-selected-owner', 7, 'fixture-engine', 'fixture-config', str(uuid4()), 40)
        self.sid = self.store.create_session(self.binding, empty_state())
        base = deepcopy(self.f.manifest)
        for key in ('cases', 'legacy_process', 'max_calls', 'max_usd', 'max_metadata_gets', 'window_seconds'):
            del base[key]
        base.update(schema='aiu07-session-grant-v1', scope='AIU07_SELECTED_CONVERSATION', run_id='session01',
                    context_path=str(Deployment.REHEARSAL.context_path), deployment='REHEARSAL',
                    source_pins={p.relative_to(session.legacy.PRODUCT).as_posix(): session.legacy.sha(p)
                                 for p in session.runtime_sources()},
                    runtime_receipts=dict(ai='fixture-only', web='fixture-only'), retained_python=[],
                    policy=dict(schema='aiu07-session-policy-v1', window_seconds=1800,
                                max_paid_turns=3, max_posts=6, max_usd='0.09', max_metadata_gets=20,
                                publication_mode=PUBLICATION_MODE, auto_renew=False),
                    bge_identity=identity(),
                    serial_model_permit=str(models.MODEL_ROOT / 'session01/approval.json'),
                    timing=dict(ai_whole_seconds=420, web_whole_seconds=435, web_http_seconds=430,
                                context_lease_seconds=480, web_lease_seconds=480, bge_score_seconds=40),
                    catalog=dict(version=self.binding.generation, attempt=str(uuid4()), manifest_sha256='a'*64,
                                 proof_path='fixture-only', proof_sha256='b'*64, ai_revision=40, web_revision=80,
                                 fx_snapshot_id=str(uuid4()), fx_valid_until='2026-11-02T00:00:00+00:00'))
        self.manifest = base
        self.path = self.root / 'manifest.json'
        self.approval = self.root / 'approval.json'
        self.save()
        permit_path = Path(self.manifest['serial_model_permit'])
        permit_path.parent.mkdir(parents=True)
        self.model_permit = dict(approved=True, scope='AIU07_SESSION_MODEL_PHASES',
                                 manifest_sha256=session.legacy.sha(self.path),
                                 generation=self.manifest['catalog']['version'], deployment='REHEARSAL',
                                 source_pins=self.manifest['source_pins'], max_minilm_starts=4,
                                 max_bge_starts=3, window_seconds=1800, paid=False, auto_renew=False,
                                 basis='Isolated fixture only, no real model authority')
        permit_path.write_text(json.dumps(self.model_permit), encoding='utf-8')
        patcher = patch.object(session, 'PRIVATE_ROOT', self.root.parent)
        patcher.start(); self.addCleanup(patcher.stop)
        patcher = patch.object(SessionRuntimeEvidence, 'verify')
        self.verify = patcher.start(); self.addCleanup(patcher.stop)
        patcher = patch.object(SessionRuntimeEvidence, 'verify_activation')
        patcher.start(); self.addCleanup(patcher.stop)
        self.grant = self.construct()
        self.budget = SharedBudget(self.f.ledger, clock=lambda: self.f.now, authorize_live=self.grant)
        self.grant.evidence.budget = self.budget
        self.grant.activate()
        self.owner = dict(approved=True, scope='AIU07_OWNER_SELECTION', manifest_sha256=self.grant.manifest_sha,
                          owner_sha256=hashlib.sha256(self.binding.owner_boundary.encode()).hexdigest(),
                          sid_sha256=hashlib.sha256(self.sid.encode()).hexdigest(), security_revision=7)
        if getattr(self,'create_owner_receipt',True):
            (self.root / 'owner.json').write_text(json.dumps(self.owner), encoding='utf-8')

    def save(self):
        self.path.write_text(json.dumps(self.manifest), encoding='utf-8')
        self.approval.write_text(json.dumps(dict(approved=True, scope='AIU07_SELECTED_CONVERSATION',
                                                manifest_sha256=session.legacy.sha(self.path),
                                                approved_at_utc=self.f.now.isoformat())), encoding='utf-8')

    def construct(self, evidence=None):
        if evidence is None:
            evidence = object.__new__(SessionRuntimeEvidence)
            evidence.manifest = deepcopy(self.manifest)
        return session.SessionGrant(self.path, self.approval, evidence, clock=lambda: self.f.now)

    def claim(self, message='fixture arbitrary shopping question', *, tid=None):
        tid = tid or str(uuid4())
        _, revision = self.store.claim(self.sid, self.binding, tid, hashlib.sha256(message.encode()).hexdigest())
        self.grant.authorize_turn(self.binding, self.sid, tid, message,
                                  ['FIXED_VND', 'USD_DERIVED'], ['extraction', 'verifier'])
        return tid, revision, [CallSpec(p, input_bytes=INPUT_BYTES[p], output_tokens=CEILINGS[p],
                                       synthetic_bound=str(session.legacy.BOUNDS[p])) for p in ('extraction', 'verifier')]

    def test_arbitrary_message_selected_owner_atomic_reserve_dispatch(self):
        tid, _, specs = self.claim('different free-form fixture question')
        branch, ids = self.budget.reserve(specs, key_remaining='1')
        self.budget.dispatch(ids['extraction'], key_remaining='1')
        body = self.f.body()
        body['messages'][0]['content'] = json.dumps(dict(latest_user_message='different free-form fixture question'))
        self.grant.before_http('POST', '/chat/completions', body)
        with self.assertRaisesRegex(GuardError, 'POST_NOT_APPROVED'):
            self.grant.before_http('POST', '/chat/completions', body)
        self.budget.settle(ids['extraction'], '.0001')
        self.budget.release(branch)
        self.assertEqual(len(self.grant._claims), 1)
        text = next((self.root / 'claimed-turns').iterdir()).read_text()
        self.assertNotIn('different free-form fixture question', text)
        self.assertNotIn(self.sid, text)

    def test_three_attempts_durable_even_if_no_post_failed_or_released(self):
        for i in range(3):
            tid, revision, _ = self.claim('fixture question ' + str(i))
            self.store.finish(self.sid, self.binding, tid, revision, outcome='REJECTED')
            self.grant.clear_turn()
        self.assertEqual(len(list((self.root / 'claimed-turns').iterdir())), 3)
        with self.assertRaisesRegex(GuardError, 'SESSION_TURN_CAP'):
            self.claim('fourth fixture question')

    def test_replay_same_claimed_turn_cannot_create_new_allowance(self):
        tid, _, _ = self.claim()
        self.grant.clear_turn()
        with self.assertRaisesRegex(GuardError, 'SESSION_TURN_ALREADY_USED'):
            self.grant.authorize_turn(self.binding, self.sid, tid, 'fixture arbitrary shopping question',
                                      ['FIXED_VND', 'USD_DERIVED'], ['extraction', 'verifier'])

    def test_owner_or_session_rejected_before_runtime_or_model_checks(self):
        self.verify.reset_mock()
        with self.assertRaisesRegex(GuardError, 'OWNER_NOT_SELECTED'):
            self.grant.authorize_resources(self.binding, str(uuid4()))
        self.verify.assert_not_called()

    def test_changed_context_message_is_not_approved(self):
        tid = str(uuid4())
        self.store.claim(self.sid, self.binding, tid, hashlib.sha256(b'original fixture').hexdigest())
        with self.assertRaisesRegex(GuardError, 'TURN_NOT_CLAIMED'):
            self.grant.authorize_turn(self.binding, self.sid, tid, 'changed fixture',
                                      ['FIXED_VND'], ['extraction', 'verifier'])

    def test_expiry_revocation_allow_settle_release_but_no_new_dispatch(self):
        _, _, specs = self.claim()
        branch, ids = self.budget.reserve(specs, key_remaining='1')
        self.budget.dispatch(ids['extraction'], key_remaining='1')
        self.f.now += timedelta(seconds=1800)
        with self.assertRaisesRegex(GuardError, 'WINDOW_CLOSED'):
            self.budget.dispatch(ids['verifier'], key_remaining='1')
        self.approval.write_text('{}', encoding='utf-8')
        self.budget.settle(ids['extraction'], '.0001')
        self.budget.release(branch)
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'], '0')

    def test_caught_reactivation_does_not_renew_expiry_and_restart_denied(self):
        original = self.grant.expires
        self.f.now += timedelta(seconds=120)
        with self.assertRaisesRegex(GuardError, 'ALREADY_CONSUMED'):
            self.grant.activate()
        self.assertEqual(self.grant.expires, original)
        with self.assertRaisesRegex(GuardError, 'ALREADY_CONSUMED'):
            self.construct()

    def test_owner_and_turn_receipt_changes_block_spend(self):
        self.claim()
        path = next((self.root / 'claimed-turns').iterdir())
        original = path.read_bytes()
        path.write_bytes(original + b' ')
        with self.assertRaisesRegex(GuardError, 'TURN_JOURNAL_CHANGED'):
            self.grant.prepare_spend()
        path.write_bytes(original)
        (self.root / 'owner.json').write_text('{}', encoding='utf-8')
        with self.assertRaisesRegex(GuardError, 'OWNER_RECEIPT_CHANGED'):
            self.grant.prepare_spend()

    def test_real_concrete_evidence_and_exact_scope_required(self):
        for fake in (True, lambda: True, self.f.evidence):
            with self.subTest(fake=type(fake).__name__), self.assertRaisesRegex(GuardError, 'CONCRETE_EVIDENCE'):
                self.construct(fake)
        self.manifest['scope'] = 'AIU06_STAGING_ONLY'
        self.save()
        with self.assertRaisesRegex(GuardError, 'MANIFEST_SCOPE'):
            self.construct()

    def test_no_extra_or_widened_policy_authority(self):
        self.manifest['policy']['auto_renew'] = True
        self.save()
        with self.assertRaisesRegex(GuardError, 'POLICY_CHANGED'):
            self.construct()


class DeploymentTests(unittest.TestCase):
    def test_only_explicit_targets_and_roles(self):
        self.assertEqual(Deployment.DEMO.account('reader'), 'thesis_ai_reader')
        self.assertEqual(Deployment.REHEARSAL.account('web'), 'thesis_web_aiu07_rehearsal_app')
        self.assertNotEqual(Deployment.DEMO.artifact_root, Deployment.REHEARSAL.artifact_root)
        with self.assertRaises(GuardError):
            Deployment.DEMO.account('migrator')


class SelectedOwnerEngineTests(unittest.TestCase):
    def test_nonselected_conversation_is_rejected_after_claim_before_model_or_provider(self):
        f = SessionAuthorizationTests('test_arbitrary_message_selected_owner_atomic_reserve_dispatch')
        f.setUp(); self.addCleanup(f.doCleanups)
        old = engine_fixture.EngineTests('test_end_skips_all_provider_calls')
        old.setUp(); self.addCleanup(old.doCleanups)
        from aiu06.live_engine import LiveEngine
        original = old.engine
        original.client.authorize_live = f.grant
        original.budget.authorize_live = f.grant
        events = []
        @contextmanager
        def resources(*args):
            events.append('MODEL_STARTED')
            yield
        engine = LiveEngine(live_grant=f.grant, store=original.store, query=original.query,
                            ranker=original.ranker, budget=original.budget, client=original.client,
                            binding=original.binding, catalog_fence=original.catalog_fence,
                            turn_seconds=420, turn_resources=resources)
        result = engine.execute(old.sid, str(uuid4()), 'fixture shopping question', ['FIXED_VND'])
        self.assertEqual((result['outcome'], result['error_code']), ('REJECTED', 'SESSION_OWNER_NOT_SELECTED'))
        self.assertEqual(events, [])
        self.assertEqual(original.client.calls, [])


if __name__ == '__main__':
    unittest.main()
