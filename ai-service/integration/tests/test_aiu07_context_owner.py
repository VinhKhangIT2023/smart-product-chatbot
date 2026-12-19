"""Persistent context/new authority and explicit owner selection, isolated fixtures."""
from copy import deepcopy
from datetime import timedelta
import hashlib
import json
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from uuid import uuid4

from aiu04.context import ContextStore, ContextError
from aiu04.guard import GuardError
from aiu07.authorization import SessionGrant
from aiu07.context_profile import epochs
from aiu07.runtime_evidence import SessionRuntimeEvidence
from aiu07.deployment import Deployment
import test_aiu07_authorization as fixtures


class ContextAcrossWindowsTests(unittest.TestCase):
    def setUp(self):
        self.f = fixtures.SessionAuthorizationTests('test_arbitrary_message_selected_owner_atomic_reserve_dispatch')
        self.f.setUp(); self.addCleanup(self.f.doCleanups)

    def next_grant(self):
        f = self.f
        f.f.now += timedelta(seconds=1801)
        root = f.root.parent / 'session02'
        root.mkdir()
        manifest = deepcopy(f.manifest)
        manifest.update(run_id='session02', serial_model_permit=str(fixtures.models.MODEL_ROOT / 'session02/approval.json'))
        path = root / 'manifest.json'
        path.write_text(json.dumps(manifest), encoding='utf-8')
        approval = root / 'approval.json'
        digest = fixtures.session.legacy.sha(path)
        approval.write_text(json.dumps(dict(approved=True, scope='AIU07_SELECTED_CONVERSATION',
                          manifest_sha256=digest, approved_at_utc=f.f.now.isoformat())), encoding='utf-8')
        evidence = object.__new__(SessionRuntimeEvidence)
        evidence.manifest = deepcopy(manifest)
        grant = SessionGrant(path, approval, evidence, clock=lambda: f.f.now)
        grant.activate()
        owner = dict(f.owner, manifest_sha256=digest)
        (root / 'owner.json').write_text(json.dumps(owner), encoding='utf-8')
        return grant

    def test_new_window_retains_state_witness_and_dedupe_not_old_authority(self):
        tid, revision, _ = self.f.claim()
        state, _ = self.f.store.load(self.f.sid, self.f.binding)
        state['history'] = [dict(role='user', content='fixture retained memory')]
        self.f.store.finish(self.f.sid, self.f.binding, tid, revision, outcome='COMMITTED',
                            state=state, result_hash='c'*64)
        old_activation = (self.f.root / 'activation.json').read_bytes()
        grant = self.next_grant()
        self.assertEqual(grant.context, self.f.grant.context)
        reopened = ContextStore(grant.context, turn_lease_seconds=480)
        self.assertEqual(reopened.load(self.f.sid, self.f.binding)[0]['history'], state['history'])
        self.assertEqual((self.f.root / 'activation.json').read_bytes(), old_activation)
        with self.assertRaisesRegex(GuardError, 'WINDOW_CLOSED'):
            self.f.grant.prepare_spend()
        with self.assertRaisesRegex(ContextError, 'TURN_ALREADY_COMMITTED'):
            reopened.claim(self.f.sid, self.f.binding, tid, hashlib.sha256(b'fixture arbitrary shopping question').hexdigest())
        self.assertEqual(len(grant._claims), 0)

    def test_unknown_and_rollback_fence_are_not_reset_by_new_window(self):
        tid, revision, _ = self.f.claim()
        self.f.store.finish(self.f.sid, self.f.binding, tid, revision, outcome='UNKNOWN')
        grant = self.next_grant()
        reopened = ContextStore(grant.context, turn_lease_seconds=480)
        with self.assertRaisesRegex(ContextError, 'BUSY_OR_UNKNOWN'):
            reopened.claim(self.f.sid, self.f.binding, str(uuid4()), 'a'*64)
        witness = json.loads(reopened.witness.read_text())
        witness[1] += 1
        reopened.witness.write_text(json.dumps(witness), encoding='utf-8')
        with self.assertRaises(ContextError):
            ContextStore(grant.context, turn_lease_seconds=480)

    def test_epochs_are_stable_and_do_not_depend_on_run_or_clock(self):
        before = epochs()
        self.next_grant()
        self.assertEqual(epochs(), before)
        self.assertEqual(ContextStore.TTL, 86400)

    def test_drain_or_insufficient_headroom_blocks_new_turn_not_inflight_cleanup(self):
        _, _, specs = self.f.claim()
        branch, ids = self.f.budget.reserve(specs,key_remaining='1')
        self.f.f.now += timedelta(seconds=1381)
        self.assertEqual(self.f.grant.local_admission()['code'], 'SESSION_WINDOW_TOO_SHORT')
        with self.assertRaisesRegex(GuardError, 'WINDOW_TOO_SHORT'):
            self.f.grant.authorize_resources(self.f.binding,self.f.sid)
        self.f.grant.prepare_spend()  # Already-admitted work can finish inside the window.
        (self.f.root/'drain.request').write_text('fixture drain',encoding='utf-8')
        self.assertEqual(self.f.grant.local_admission()['code'], 'SESSION_DRAINING')
        self.f.budget.release(branch)


class OwnerBootstrapTests(unittest.TestCase):
    def setUp(self):
        self.f = fixtures.SessionAuthorizationTests('test_arbitrary_message_selected_owner_atomic_reserve_dispatch')
        self.f.create_owner_receipt = False
        self.f.setUp(); self.addCleanup(self.f.doCleanups)
        self.e = object.__new__(SessionRuntimeEvidence)
        self.e.manifest = self.f.manifest
        self.e.deployment = Deployment.REHEARSAL
        self.e._web_password = 'FIXTURE_ONLY'
        self.public_id = str(uuid4())
        b = self.f.binding
        self.binding = dict(owner_boundary=b.owner_boundary, security_revision=b.security_revision,
                            engine_epoch=b.engine_epoch, config_epoch=b.config_epoch,
                            catalog_version=b.generation, publication_revision=b.publication_revision)
        self.selection = dict(approved=True, scope='AIU07_OWNER_SELECTION_REQUEST',
                              manifest_sha256=self.f.grant.manifest_sha, conversation_public_id=self.public_id)
        (self.f.root / 'selection.json').write_text(json.dumps(self.selection), encoding='utf-8')

    def resolve(self, *, sid=None, binding=None):
        queries = []
        class Cursor:
            def __enter__(inner): return inner
            def __exit__(inner,*args): pass
            def execute(inner, sql, args=None): queries.append((sql,args))
            def fetchall(inner): return [(self.f.sid if sid is None else sid, json.dumps(self.binding if binding is None else binding))]
        db = SimpleNamespace(cursor=Cursor, rollback=lambda:None, close=lambda:None)
        with patch.object(Deployment, 'connect', return_value=db):
            result = self.e.resolve_selected_owner(self.f.binding, self.f.sid)
        self.assertEqual(queries[-1][1], (self.public_id,))
        self.assertTrue(all(q[0].startswith(('SET TRANSACTION READ ONLY','START TRANSACTION WITH CONSISTENT SNAPSHOT','SELECT ')) for q in queries))
        return result

    def test_resource_hook_arms_from_selection_once_without_initial_failed_question(self):
        owner=self.resolve()
        # Only the SQL selection check is substituted here; hook/journal logic
        # and exact concrete evidence remain the real implementation.
        with patch.object(self.f.grant.evidence,'resolve_selected_owner',return_value=owner) as resolve:
            self.f.grant.authorize_resources(self.f.binding,self.f.sid)
            self.f.grant.authorize_resources(self.f.binding,self.f.sid)
        self.assertEqual(resolve.call_count,1)
        self.assertTrue((self.f.root/'owner.json').exists())
        self.assertEqual(len(self.f.grant._claims),0)

    def test_only_preselected_committed_web_binding_can_arm_owner(self):
        owner = self.resolve()
        self.assertEqual(owner['owner_sha256'], self.f.owner['owner_sha256'])
        self.assertEqual(owner['sid_sha256'], self.f.owner['sid_sha256'])
        with self.assertRaisesRegex(GuardError, 'OWNER_NOT_SELECTED'):
            self.resolve(sid=str(uuid4()))
        with self.assertRaisesRegex(GuardError, 'OWNER_NOT_SELECTED'):
            self.resolve(binding=dict(self.binding, security_revision=999))

    def test_missing_explicit_selection_does_not_adopt_first_owner(self):
        (self.f.root / 'selection.json').write_text('{}', encoding='utf-8')
        with patch.object(Deployment, 'connect') as connect, self.assertRaisesRegex(GuardError, 'SELECTION_REQUIRED'):
            self.e.resolve_selected_owner(self.f.binding, self.f.sid)
        connect.assert_not_called()


if __name__ == '__main__':
    unittest.main()
