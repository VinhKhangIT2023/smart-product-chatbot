"""AIU07 one-use, operator-selected conversation grant; no authority on import.

SharedBudget remains the atomic ledger writer. Its AIU06 reservation, dispatch,
body and settlement fences are reused, with a new exact scope and concrete
runtime evidence. Durable private turn claims count admitted paid attempts,
including failures; a failed attempt never silently restores a turn allowance.
"""
from contextlib import closing
from contextvars import ContextVar
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import threading
import time
from uuid import UUID

from aiu06 import authorization as legacy
from .deployment import Deployment
from .session_policy import (MAX_METADATA_GETS, MAX_PAID_TURNS, MAX_POSTS, MAX_USD,
                             OwnerPin, SessionWindow, WINDOW_SECONDS, check_capacity,
                             require, validate_policy, session_profile, DEMO3)

PRIVATE_ROOT = legacy.AI / 'tmp/aiu07/private/sessions'


def runtime_sources():
    return (legacy.runtime_sources() | set((legacy.AI / 'integration/aiu07').glob('*.py')) |
            set((legacy.AI/'scripts').glob('aiu07*.py')) | set((legacy.AI/'scripts').glob('aiu07*.ps1')) |
            {legacy.PRODUCT/'web-platform/scripts/aiu07_service.ps1',
             legacy.PRODUCT/'thesis-hub/scripts/aiu07_rehearsal_accounts.ps1'})


class SessionGrant(legacy.LiveGrant):
    profile = DEMO3
    MAX_CALLS = MAX_POSTS
    MAX_USD = MAX_USD
    MAX_METADATA = MAX_METADATA_GETS

    def __init__(self, manifest_path, approval_path, evidence,
                 *, clock=lambda: datetime.now(timezone.utc), profile='DEMO3'):
        from .runtime_evidence import SessionRuntimeEvidence
        self.path = Path(manifest_path).resolve()
        self.approval_path = Path(approval_path).resolve()
        self.clock = clock
        self.profile = session_profile(profile)
        self.MAX_CALLS = self.profile.posts
        self.MAX_USD = self.profile.usd
        self.MAX_METADATA = self.profile.metadata
        self.manifest = legacy.read(self.path)
        self.manifest_sha = legacy.sha(self.path)
        self.root = self.path.parent
        self.approval_sha = legacy.sha(self.approval_path)
        self._schema()
        require(type(evidence) is SessionRuntimeEvidence and evidence.manifest == self.manifest,
                'SESSION_CONCRETE_EVIDENCE_REQUIRED')
        require(evidence.profile is self.profile, 'SESSION_PROFILE_MISMATCH')
        self.evidence = evidence
        self._approval()
        self.context = Path(self.manifest['context_path']).resolve()
        require(self.context.is_file(), 'LIVE_EXISTING_CONTEXT_JOURNAL_REQUIRED')
        require(not (self.root / 'activation.json').exists()
                and not (self.root / 'claimed-turns').exists(), 'SESSION_ALREADY_CONSUMED')
        self._context = ContextVar('aiu07_selected_turn', default=None)
        self._lock = threading.RLock()
        self.metadata_gets = self.posts = 0
        self.expires = self.monotonic_end = self._session_window = self._activation_pid = None
        self._approved_sha = self.manifest_sha
        self._owner_sha = None
        self._claims = {}
        self.window_seconds = self.profile.window_seconds

    def _schema(self):
        # The existing read-only preflight calls this with a data-only namespace.
        # Its historical no-profile caller continues to validate DEMO3 only.
        profile = getattr(self, 'profile', DEMO3)
        m = self.manifest
        fields = {'schema', 'scope', 'run_id', 'ledger_path', 'context_path', 'model', 'endpoint',
                  'policy', 'deployment', 'files', 'source_pins', 'runtime_receipts', 'policy_hashes',
                  'baseline_reservations', 'retained_python', 'catalog', 'bge_identity',
                  'serial_model_permit', 'timing'}
        require(set(m) == fields and m['schema'] == ('aiu07-session-grant-v1' if profile.name == 'DEMO3' else 'm9a-session-grant-v1')
                and m['scope'] == profile.scope, 'SESSION_MANIFEST_SCOPE_INVALID')
        validate_policy(m['policy'], profile=profile)
        require(type(m['run_id']) is str and re.fullmatch('[a-z0-9-]{1,32}', m['run_id']),
                'LIVE_RUN_ID_INVALID')
        root = (PRIVATE_ROOT / m['run_id']).resolve()
        require(root.is_relative_to(PRIVATE_ROOT.resolve()) and self.path == root / 'manifest.json'
                and self.approval_path == root / 'approval.json', 'SESSION_PRIVATE_ROOT_INVALID')
        require(Path(m['ledger_path']).resolve() == legacy.LEDGER.resolve(), 'LIVE_SHARED_LEDGER_REQUIRED')
        require(m['deployment'] in Deployment.__members__, 'SESSION_DEPLOYMENT_INVALID')
        require(Path(m['context_path']).resolve() == Deployment[m['deployment']].context_path.resolve(),
                'LIVE_CONTEXT_PATH_INVALID')
        require(m['model'] == legacy.MODEL and m['endpoint'] == legacy.ENDPOINT, 'LIVE_PROVIDER_CHANGED')
        require(set(m['files']) == legacy.ROLES and set(m['runtime_receipts']) == {'ai', 'web'},
                'LIVE_PIN_COVERAGE_INVALID')
        require(type(m['source_pins']) is dict and set(m['source_pins']) ==
                {p.relative_to(legacy.PRODUCT).as_posix() for p in runtime_sources()}, 'LIVE_SOURCE_SET_INVALID')
        for name, digest in m['source_pins'].items():
            require((legacy.PRODUCT / name).resolve().is_relative_to(legacy.PRODUCT.resolve())
                    and type(digest) is str and re.fullmatch('[a-f0-9]{64}', digest), 'LIVE_SOURCE_PIN_INVALID')
        require(set(m['policy_hashes']) == {'policy', 'standing_policy'}, 'LIVE_POLICY_PINS_REQUIRED')
        require(type(m['baseline_reservations']) is list and
                all(type(v) is str for v in m['baseline_reservations']) and
                len(set(m['baseline_reservations'])) == len(m['baseline_reservations']), 'LIVE_BASELINE_INVALID')
        require(type(m['retained_python']) is list, 'LIVE_CALLER_INVENTORY_REQUIRED')
        require(m['files']['legacy_reader']['sha256'] == legacy.COMPATIBLE_READER_SHA and
                m['files']['legacy_entry']['sha256'] == legacy.LEGACY_ENTRY_SHA, 'LIVE_COMPATIBLE_READER_REQUIRED')
        from aiu06.serial_identity import identity
        require(m['bge_identity'] == identity(), 'LIVE_SERIAL_IDENTITY_REQUIRED')
        require(m['timing'] == dict(ai_whole_seconds=420, web_whole_seconds=435, web_http_seconds=430,
                                  context_lease_seconds=480, web_lease_seconds=480, bge_score_seconds=40),
                'LIVE_SERIAL_TIMING_REQUIRED')
        permit = Path(m['serial_model_permit']).resolve()
        from .model_window import MODEL_ROOT
        require(permit == (MODEL_ROOT / m['run_id'] / 'approval.json').resolve(),
                'SESSION_MODEL_PERMIT_ROOT_INVALID')
        from .runtime_evidence import publication_pin
        publication_pin(m['catalog'])

    def _approval(self):
        require(legacy.sha(self.approval_path) == self.approval_sha, 'SESSION_APPROVAL_CHANGED')
        value = legacy.read(self.approval_path)
        require(value.get('approved') is True and value.get('scope') == self.profile.scope
                and value.get('manifest_sha256') == self.manifest_sha, 'SESSION_EXACT_APPROVAL_REQUIRED')
        if self.manifest['deployment']=='DEMO':
            from .task_memory import check
            check(value,self.root,profile=self.profile)
        return value

    def activate(self):
        # Do not mutate expiry before the exclusive marker succeeds. Even a
        # caught FileExistsError must never extend the current window.
        with self._lock:
            require(self._session_window is None, 'SESSION_ALREADY_CONSUMED')
            receipt = self._approval()
            now = self.clock()
            approved = datetime.fromisoformat(receipt['approved_at_utc'].replace('Z', '+00:00'))
            require(approved.tzinfo is not None and timedelta(0) <= now - approved <= timedelta(minutes=10),
                    'LIVE_APPROVAL_ACTIVATION_EXPIRED')
            require(legacy.sha(self.path) == self.manifest_sha, 'LIVE_MANIFEST_CHANGED')
            window = SessionWindow(now, time.monotonic(), self.profile)
            # Static native/SQL/proof/ledger checks only. Models are admitted
            # after this marker starts the one shared session/model clock.
            self.evidence.verify_activation()
            expires = now + timedelta(seconds=self.profile.window_seconds)
            with (self.root / 'activation.json').open('x', encoding='utf-8') as stream:
                json.dump(dict(manifest_sha256=self.manifest_sha, pid=os.getpid(),
                               process_created_us=legacy.process_time(os.getpid()),
                               activated_at=now.isoformat(), expires_at=expires.isoformat()), stream)
                stream.flush()
                os.fsync(stream.fileno())
            self.expires = expires
            self.monotonic_end = window.started_monotonic + self.profile.window_seconds
            self._session_window = window
            self._activation_pid = os.getpid()

    def _window(self):
        super()._window()
        require(self._activation_pid == os.getpid(), 'SESSION_PROCESS_CHANGED')
        self._session_window.check(self.clock(), time.monotonic())
        if self._owner_sha is not None:
            require(legacy.sha(self.root / 'owner.json') == self._owner_sha, 'SESSION_OWNER_RECEIPT_CHANGED')
        claims = self.root / 'claimed-turns'
        actual = set(claims.iterdir()) if claims.exists() else set()
        require(actual == set(self._claims), 'SESSION_TURN_JOURNAL_CHANGED')
        require(all(legacy.sha(path) == digest for path, digest in self._claims.items()),
                'SESSION_TURN_JOURNAL_CHANGED')

    def authorize_turn(self, binding, sid, tid, message, modes, phases):
        require(self._context.get() is None, 'LIVE_SCOPE_ALREADY_ACTIVE')
        require(type(tid) is str and str(UUID(tid)) == tid and type(message) is str
                and 1 <= len(message) <= 2000, 'SESSION_TURN_INVALID')
        require(type(phases) in (tuple, list) and tuple(phases) in
                ((), ('extraction', 'verifier'), ('verifier',)), 'SESSION_PAID_PHASES_INVALID')
        require(type(modes) in (tuple, list) and 1 <= len(modes) <= 2 and
                all(v in ('FIXED_VND', 'USD_DERIVED') for v in modes)
                and len(set(modes)) == len(modes), 'SESSION_MODES_INVALID')
        owner = self._selected_owner(binding, sid)
        require(owner.get('approved') is True and owner.get('scope') == 'AIU07_OWNER_SELECTION'
                and owner.get('manifest_sha256') == self.manifest_sha, 'SESSION_OWNER_NOT_SELECTED')
        pin = OwnerPin(owner['owner_sha256'], owner['sid_sha256'], owner['security_revision'])
        pin.check(binding.owner_boundary, sid, binding.security_revision)
        self._active()
        require(binding.generation == self.manifest['catalog']['version']
                and binding.publication_revision == self.manifest['catalog']['ai_revision'],
                'LIVE_CATALOG_CHANGED')
        digest = hashlib.sha256(message.encode()).hexdigest()
        with closing(sqlite3.connect(self.context.as_uri() + '?mode=ro', uri=True, timeout=3)) as db:
            rows = db.execute('SELECT s.binding,t.sid,t.state,t.message_hash FROM turns t '
                              'JOIN sessions s ON s.sid=t.sid WHERE t.tid=?', (tid,)).fetchall()
        require(rows == [(binding.digest(), sid, 'CLAIMED', digest)], 'SESSION_TURN_NOT_CLAIMED')
        with self._lock:
            self._window()
            owner_sha = legacy.sha(self.root / 'owner.json')
            if phases:
                require(len(self._claims) < self.profile.paid_turns, 'SESSION_TURN_CAP')
                require(not any(path.name.endswith('-' + tid + '.json') for path in self._claims),
                        'SESSION_TURN_ALREADY_USED')
                claims = self.root / 'claimed-turns'
                claims.mkdir(exist_ok=True)
                path = claims / (str(len(self._claims) + 1) + '-' + tid + '.json')
                # Exclusive append-only claim precedes metadata/reserve/POST.
                # No prompts or owner IDs are written to this journal.
                with path.open('x', encoding='utf-8') as stream:
                    json.dump(dict(manifest_sha256=self.manifest_sha, turn_id=tid,
                                   binding_sha256=binding.digest(), message_sha256=digest,
                                   phases=list(phases), owner_receipt_sha256=owner_sha), stream)
                    stream.flush()
                    os.fsync(stream.fileno())
                self._claims[path] = legacy.sha(path)
            self._owner_sha = owner_sha
        case = dict(turn_id=tid, message_sha256=digest, modes=sorted(modes), phases=list(phases))
        self._context.set(dict(kind='turn', case=case, sid=sid, ids={}, posted=set(), rid=None))

    def authorize_resources(self, binding, sid):
        # Called after ContextStore.claim and before serial model admission.
        # A non-selected conversation must not spend offline cold-start permits.
        require(not (self.root / 'drain.request').exists(), 'SESSION_DRAINING')
        require(self.remaining_seconds() >= 420, 'SESSION_WINDOW_TOO_SHORT')
        owner = self._selected_owner(binding, sid)
        require(owner.get('approved') is True and owner.get('scope') == 'AIU07_OWNER_SELECTION'
                and owner.get('manifest_sha256') == self.manifest_sha, 'SESSION_OWNER_NOT_SELECTED')
        OwnerPin(owner['owner_sha256'], owner['sid_sha256'], owner['security_revision']).check(
            binding.owner_boundary, sid, binding.security_revision)
        self._active()

    def _selected_owner(self, binding, sid):
        self._window()
        path = self.root / 'owner.json'
        with self._lock:
            if not path.exists():
                # The operator selects the web conversation in advance. Only
                # its committed binding can arm this one owner, never whoever
                # happens to submit the first request.
                owner = self.evidence.resolve_selected_owner(binding, sid)
                OwnerPin(owner['owner_sha256'], owner['sid_sha256'], owner['security_revision']).check(
                    binding.owner_boundary, sid, binding.security_revision)
                with path.open('x', encoding='utf-8') as stream:
                    json.dump(owner, stream)
                    stream.flush(); os.fsync(stream.fileno())
                self._owner_sha = legacy.sha(path)
            return legacy.read(path)

    def authorize_reserve(self, db, specs, summary):
        super().authorize_reserve(db, specs, summary)
        count, liability = self._usage(db)
        check_capacity(paid_turns=len(self._claims), posts=count, liability_usd=liability,
                       phases=tuple(self._turn()['case']['phases']), profile=self.profile)

    def local_admission(self):
        if (self.root / 'drain.request').exists():
            return dict(available=False, code='SESSION_DRAINING')
        result = super().local_admission()
        if result['available'] and self.remaining_seconds() < 420:
            return dict(available=False, code='SESSION_WINDOW_TOO_SHORT')
        if result['available'] and len(self._claims) >= self.profile.paid_turns:
            return dict(available=False, code='SESSION_TURN_CAP')
        return result

    def remaining_seconds(self):
        if self.expires is None or self.monotonic_end is None:
            return 0
        return min((self.expires-self.clock()).total_seconds(), self.monotonic_end-time.monotonic())
