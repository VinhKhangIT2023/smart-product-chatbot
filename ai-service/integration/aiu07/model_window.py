"""One-use local model budget linked to the session's existing 30-minute clock."""
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
from contextlib import closing
import threading
from uuid import uuid4

from aiu06 import authorization as legacy
from .session_policy import WINDOW_SECONDS, require, manifest_profile

MODEL_ROOT = legacy.AI / 'tmp/aiu07/private/models'
CAPS = {'minilm': 4, 'bge': 3}


def read_model_permit(path, manifest, manifest_sha):
    profile = manifest_profile(manifest)
    path = Path(path).resolve()
    require(path == (MODEL_ROOT / manifest['run_id'] / 'approval.json').resolve(),
            'SESSION_MODEL_PERMIT_ROOT_INVALID')
    value = legacy.read(path)
    require(set(value) == {'approved', 'scope', 'manifest_sha256', 'generation', 'deployment',
                          'source_pins', 'max_minilm_starts', 'max_bge_starts', 'window_seconds',
                          'paid', 'auto_renew', 'basis'} and
            value['approved'] is True and value['scope'] == ('AIU07_SESSION_MODEL_PHASES' if profile.name == 'DEMO3' else 'M9A_SESSION_MODEL_PHASES')
            and value['manifest_sha256'] == manifest_sha and
            value['generation'] == manifest['catalog']['version'] and
            value['deployment'] == manifest['deployment'] and value['source_pins'] == manifest['source_pins']
            and type(value['max_minilm_starts']) is int and value['max_minilm_starts'] == profile.minilm_starts
            and type(value['max_bge_starts']) is int and value['max_bge_starts'] == profile.bge_starts
            and type(value['window_seconds']) is int and value['window_seconds'] == profile.window_seconds
            and value['paid'] is False and value['auto_renew'] is False
            and type(value['basis']) is str and bool(value['basis']), 'SESSION_MODEL_SCOPE_INVALID')
    return path, value


def minilm_case(generation, proof_sha256, deployment):
    return hashlib.sha256(json.dumps(dict(generation=generation, proof_sha256=proof_sha256,
                                         deployment=deployment), sort_keys=True).encode()).hexdigest()


class SessionModelWindow:
    def __init__(self, grant):
        from .authorization import SessionGrant
        require(type(grant) is SessionGrant, 'SESSION_MODEL_CONCRETE_GRANT_REQUIRED')
        grant._window()
        self.grant = grant
        self.caps = dict(minilm=grant.profile.minilm_starts, bge=grant.profile.bge_starts)
        self.path, self.permit = read_model_permit(grant.manifest['serial_model_permit'],
                                                 grant.manifest, grant.manifest_sha)
        self.permit_sha = legacy.sha(self.path)
        self.lock = threading.RLock()
        self.counts = dict(minilm=0, bge=0)
        self._claims = {}
        self._scopes = set()
        self.activation = self.path.with_name('activation.json')
        # An existing marker is never removed, reset or adopted by a new owner.
        with self.activation.open('x', encoding='utf-8') as stream:
            json.dump(dict(manifest_sha256=grant.manifest_sha, permit_sha256=self.permit_sha,
                           controller_pid=os.getpid(), session_root=str(grant.root),
                           expires_at=grant.expires.isoformat()), stream)
            stream.flush(); os.fsync(stream.fileno())
        self.activation_sha = legacy.sha(self.activation)

    def _guard(self):
        self.grant._window()
        require(legacy.sha(self.path) == self.permit_sha and legacy.sha(self.activation) == self.activation_sha,
                'SESSION_MODEL_AUTHORITY_CHANGED')
        read_model_permit(self.path, self.grant.manifest, self.grant.manifest_sha)
        actual = set(self.path.parent.glob('case-*.json'))
        require(actual == set(self._claims) and
                all(legacy.sha(p) == digest for p, digest in self._claims.items()), 'SESSION_MODEL_CLAIMS_CHANGED')

    def available(self):
        try:
            self._guard()
            # Exhausted cold-start budgets still allow in-memory readiness and
            # free web detail/history/cart. The next claim checks its phase cap.
            return True
        except (RuntimeError, OSError, ValueError, KeyError):
            return False

    def _claim(self, phase, case_sha):
        with self.lock:
            self._guard()
            require(phase in self.caps and type(case_sha) is str and re.fullmatch('[a-f0-9]{64}', case_sha),
                    'SESSION_MODEL_CASE_INVALID')
            require(self.counts[phase] < self.caps[phase], 'SESSION_MODEL_COLD_CAP')
            if phase == 'minilm' and self.counts[phase] == 0 and self.grant._context.get() is None:
                tid = None  # One startup proof verification, no BGE probe.
            else:
                tid = self.grant._turn()['case']['turn_id']
            require((phase, tid) not in self._scopes, 'SESSION_MODEL_PHASE_ALREADY_USED')
            self.counts[phase] += 1
            path = self.path.with_name('case-' + uuid4().hex + '.json')
            with path.open('x', encoding='utf-8') as stream:
                json.dump(dict(manifest_sha256=self.grant.manifest_sha, permit_sha256=self.permit_sha,
                               controller_pid=os.getpid(), phase=phase, ordinal=self.counts[phase],
                               case_sha256=case_sha, turn_id=tid), stream)
                stream.flush(); os.fsync(stream.fileno())
            self._claims[path] = legacy.sha(path)
            self._scopes.add((phase, tid))
            return dict(serial_grant_path=str(path), serial_case_sha256=case_sha)

    def claim(self, case_sha):
        return self._claim('bge', case_sha)

    def claim_minilm(self, generation, proof_sha256):
        m = self.grant.manifest
        require(generation == m['catalog']['version'] and proof_sha256 == m['catalog']['proof_sha256'],
                'SESSION_MODEL_CATALOG_CHANGED')
        return self._claim('minilm', minilm_case(generation, proof_sha256, m['deployment']))


def verify_session_case(path, case_sha, phase):
    """Child-side check before importing either model; consumes one exact case."""
    from .authorization import PRIVATE_ROOT, runtime_sources
    path = Path(path).resolve()
    require(path.parent.parent == MODEL_ROOT.resolve() and path.name.startswith('case-')
            and path.suffix == '.json' and phase in CAPS, 'SESSION_MODEL_CASE_ROOT_INVALID')
    model_activation = legacy.read(path.with_name('activation.json'))
    session_root = Path(model_activation['session_root']).resolve()
    require(session_root == (PRIVATE_ROOT / path.parent.name).resolve(), 'SESSION_MODEL_SESSION_ROOT_INVALID')
    manifest_path = session_root / 'manifest.json'
    manifest = legacy.read(manifest_path)
    profile = manifest_profile(manifest)
    manifest_sha = legacy.sha(manifest_path)
    permit_path, permit = read_model_permit(path.with_name('approval.json'), manifest, manifest_sha)
    approval = legacy.read(session_root / 'approval.json')
    require(approval.get('approved') is True and approval.get('scope') == profile.scope
            and approval.get('manifest_sha256') == manifest_sha, 'SESSION_EXACT_APPROVAL_REQUIRED')
    require({p.relative_to(legacy.PRODUCT).as_posix(): legacy.sha(p) for p in runtime_sources()}
            == manifest['source_pins'], 'LIVE_SOURCE_SET_CHANGED')
    activation = legacy.read(session_root / 'activation.json')
    until = datetime.fromisoformat(activation['expires_at'])
    started = datetime.fromisoformat(activation['activated_at'])
    now = datetime.now(timezone.utc)
    require(activation['manifest_sha256'] == manifest_sha and until.tzinfo is not None
            and started.tzinfo is not None and (until - started).total_seconds() == profile.window_seconds
            and started <= now < until and model_activation['expires_at'] == activation['expires_at'],
            'SESSION_MODEL_WINDOW_CLOSED')
    case = legacy.read(path)
    require(set(case) == {'manifest_sha256', 'permit_sha256', 'controller_pid', 'phase', 'ordinal', 'case_sha256', 'turn_id'}
            and case['manifest_sha256'] == model_activation['manifest_sha256'] == manifest_sha
            and case['permit_sha256'] == model_activation['permit_sha256'] == legacy.sha(permit_path)
            and case['controller_pid'] == model_activation['controller_pid'] == activation['pid'] == os.getppid()
            and legacy.process_time(activation['pid']) == activation['process_created_us']
            and case['phase'] == phase and case['case_sha256'] == case_sha
            and type(case['ordinal']) is int and 1 <= case['ordinal'] <= dict(minilm=profile.minilm_starts, bge=profile.bge_starts)[phase],
            'SESSION_MODEL_CASE_BINDING_INVALID')
    if case['turn_id'] is None:
        require(phase == 'minilm' and case['ordinal'] == 1, 'SESSION_MODEL_STARTUP_SCOPE_INVALID')
    else:
        tid = case['turn_id']
        require(type(tid) is str and re.fullmatch('[0-9a-f-]{36}', tid), 'SESSION_MODEL_TURN_INVALID')
        claims = list((session_root / 'claimed-turns').glob('*-' + tid + '.json'))
        require(len(claims) == 1, 'SESSION_MODEL_TURN_NOT_CLAIMED')
        claim = legacy.read(claims[0])
        from .deployment import Deployment
        context = Path(manifest['context_path']).resolve()
        require(context == Deployment[manifest['deployment']].context_path.resolve(), 'LIVE_CONTEXT_PATH_INVALID')
        with closing(sqlite3.connect(context.as_uri() + '?mode=ro', uri=True)) as db:
            rows = db.execute('SELECT s.binding,t.message_hash,t.state FROM turns t '
                              'JOIN sessions s ON s.sid=t.sid WHERE t.tid=?', (tid,)).fetchall()
        require(len(rows) == 1 and rows[0][:2] == (claim['binding_sha256'], claim['message_sha256'])
                and rows[0][2] in ('CLAIMED', 'DISPATCHED'), 'SESSION_MODEL_TURN_NOT_CLAIMED')
    with path.with_suffix('.claimed').open('x', encoding='utf-8') as stream:
        json.dump(dict(case_sha256=case_sha, phase=phase), stream)
        stream.flush(); os.fsync(stream.fileno())
    return until, manifest['deployment']
