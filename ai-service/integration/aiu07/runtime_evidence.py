"""Concrete read-only evidence for an AIU07 selected-conversation grant."""
from copy import deepcopy
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import hashlib
import json
import os
from pathlib import Path
from uuid import UUID

from aiu06 import authorization as legacy
from .deployment import Deployment
from .session_policy import PublicationPin, MAX_POSTS, MAX_USD, require, session_profile, validate_policy, DEMO3

CHAT_WORKER_FLAGS = {
    'thesis.fx.worker-enabled': False,
    'thesis.fx.fetch-enabled': False,
    'thesis.catalog.continuous-enabled': False,
    'thesis.catalog.freeze-enabled': False,
    'thesis.catalog.sync-worker-enabled': False,
}


def publication_pin(catalog):
    fields = {'version', 'attempt', 'manifest_sha256', 'proof_path', 'proof_sha256',
              'ai_revision', 'web_revision', 'fx_snapshot_id', 'fx_valid_until'}
    require(type(catalog) is dict and set(catalog) == fields, 'SESSION_CATALOG_SCHEMA_INVALID')
    require(type(catalog['attempt']) is str and str(UUID(catalog['attempt'])) == catalog['attempt'],
            'SESSION_CATALOG_ATTEMPT_INVALID')
    return PublicationPin(catalog['version'], catalog['ai_revision'], catalog['web_revision'],
                          catalog['manifest_sha256'], catalog['proof_sha256'],
                          catalog['fx_snapshot_id'],
                          datetime.fromisoformat(catalog['fx_valid_until'].replace('Z', '+00:00')))


class SessionRuntimeEvidence:
    profile = DEMO3
    @property
    def grant_root(self):
        from .authorization import PRIVATE_ROOT
        return (PRIVATE_ROOT / self.manifest['run_id']).resolve()

    def __init__(self, manifest, control, product=None, *, web_password, ai_password, profile='DEMO3'):
        from aiu06.serial_product import SerialProduct
        from src.catalog_control import CatalogControl
        require((product is None or type(product) is SerialProduct) and type(control) is CatalogControl,
                'SESSION_CONCRETE_RUNTIME_REQUIRED')
        self.manifest = deepcopy(manifest)
        self.profile = session_profile(profile)
        require(manifest.get('scope') == self.profile.scope, 'SESSION_PROFILE_MISMATCH')
        validate_policy(manifest.get('policy'), profile=self.profile)
        self.control, self.product = control, product
        self.deployment = Deployment[manifest['deployment']]
        self._web_password, self._ai_password = web_password, ai_password
        self.budget = None

    def resolve_selected_owner(self, binding, sid):
        selection = legacy.read(self.grant_root / 'selection.json')
        require(set(selection) == {'approved','scope','manifest_sha256','conversation_public_id'}
                and selection['approved'] is True and selection['scope'] == 'AIU07_OWNER_SELECTION_REQUEST'
                and selection['manifest_sha256'] == legacy.sha(self.grant_root / 'manifest.json'),
                'SESSION_OWNER_SELECTION_REQUIRED')
        public_id = selection['conversation_public_id']
        require(type(public_id) is str and str(UUID(public_id)) == public_id, 'SESSION_OWNER_SELECTION_INVALID')
        expected = dict(owner_boundary=binding.owner_boundary, security_revision=binding.security_revision,
                        engine_epoch=binding.engine_epoch, config_epoch=binding.config_epoch,
                        catalog_version=binding.generation, publication_revision=binding.publication_revision)
        db = self.deployment.connect('web', self._web_password)
        try:
            with db.cursor() as cursor:
                cursor.execute('SET TRANSACTION READ ONLY')
                cursor.execute('START TRANSACTION WITH CONSISTENT SNAPSHOT')
                cursor.execute('SELECT ai_session_id,ai_binding_json FROM conversations WHERE public_id=%s', (public_id,))
                rows = cursor.fetchall()
                require(len(rows) == 1 and rows[0][0] == sid and rows[0][1] is not None
                        and json.loads(rows[0][1]) == expected, 'SESSION_OWNER_NOT_SELECTED')
        finally:
            db.rollback(); db.close()
        return dict(approved=True, scope='AIU07_OWNER_SELECTION', manifest_sha256=selection['manifest_sha256'],
                    owner_sha256=hashlib.sha256(binding.owner_boundary.encode()).hexdigest(),
                    sid_sha256=hashlib.sha256(sid.encode()).hexdigest(), security_revision=binding.security_revision)

    def bind_product(self, product):
        from aiu06.serial_product import SerialProduct
        require(self.product is None and type(product) is SerialProduct, 'SESSION_CONCRETE_RUNTIME_REQUIRED')
        self.product = product

    def _read_publication(self):
        m = self.manifest
        expected = publication_pin(m['catalog'])
        db = self.deployment.connect('web', self._web_password)
        try:
            with db.cursor() as cursor:
                cursor.execute('SET TRANSACTION READ ONLY')
                cursor.execute('START TRANSACTION WITH CONSISTENT SNAPSHOT')
                cursor.execute('SELECT p.state,p.revision,g.public_id,g.proof_json,m.body,j.state '
                               'FROM publication_control p JOIN catalog_generations g ON g.id=p.active_generation_id '
                               'JOIN catalog_manifests m ON m.generation_id=g.id '
                               'JOIN catalog_sync_jobs j ON j.generation_id=g.id WHERE p.id=1')
                rows = cursor.fetchall()
                require(len(rows) == 1, 'SESSION_WEB_PUBLICATION_MISSING')
                state, revision, generation, web_proof, body, job = rows[0]
                require(state == 'AVAILABLE' and job == 'DONE' and generation == expected.generation
                        and revision == expected.web_revision and
                        hashlib.sha256(bytes(body)).hexdigest() == expected.manifest_sha256,
                        'SESSION_WEB_PUBLICATION_CHANGED')
                manifest = json.loads(bytes(body))
                require(manifest['fx_snapshot']['id'] == expected.fx_snapshot_id, 'SESSION_FX_CHANGED')
                cursor.execute('SELECT state,source_updated_at FROM fx_snapshots WHERE public_id=%s',
                               (expected.fx_snapshot_id,))
                fx = cursor.fetchall()
                require(len(fx) == 1 and fx[0][0] == 'VALIDATED', 'SESSION_FX_UNAVAILABLE')
                source = fx[0][1]
                require(isinstance(source, datetime), 'SESSION_FX_TIME_INVALID')
                if source.tzinfo is None:
                    source = source.replace(tzinfo=timezone.utc)
                require(source + timedelta(hours=72) == expected.fx_valid_until, 'SESSION_FX_TTL_CHANGED')
                cursor.execute("SELECT COUNT(*) FROM catalog_sync_jobs WHERE state<>'DONE'")
                require(cursor.fetchone() == (0,), 'SESSION_CATALOG_NOT_DRAINED')
        finally:
            db.rollback()
            db.close()
        db = self.deployment.connect('reader', self._ai_password)
        try:
            with db.cursor() as cursor:
                cursor.execute('SET TRANSACTION READ ONLY')
                cursor.execute('START TRANSACTION WITH CONSISTENT SNAPSHOT')
                cursor.execute('SELECT active_version,manifest_sha256,revision FROM ai_generation_control WHERE id=1')
                require(cursor.fetchone() == (expected.generation, expected.manifest_sha256, expected.ai_revision),
                        'LIVE_CATALOG_CHANGED')
                cursor.execute('SELECT g.proof_body,p.attempt,g.state FROM ai_catalog_generations g '
                               'JOIN ai_generation_preparations p ON p.version=g.version WHERE g.version=%s',
                               (expected.generation,))
                rows = cursor.fetchall()
                require(len(rows) == 1 and rows[0][1:] == (m['catalog']['attempt'], 'ACTIVE'),
                        'SESSION_AI_PUBLICATION_CHANGED')
                proof = bytes(rows[0][0])
                require(hashlib.sha256(proof).hexdigest() == expected.proof_sha256
                        and json.loads(proof, parse_float=Decimal) == json.loads(web_proof, parse_float=Decimal),
                        'SESSION_CROSS_DATABASE_PROOF_CHANGED')
        finally:
            db.rollback()
            db.close()
        return expected, proof

    def verify_activation(self):
        self._verify(need_web=False, need_product=False)

    def verify(self, *, need_web):
        self._verify(need_web=need_web, need_product=True)

    def _verify(self, *, need_web, need_product):
        from .authorization import runtime_sources
        m = self.manifest
        require({p.relative_to(legacy.PRODUCT).as_posix(): legacy.sha(p) for p in runtime_sources()}
                == m['source_pins'], 'LIVE_SOURCE_SET_CHANGED')
        for row in m['files'].values():
            path = Path(row['path']).resolve()
            require(path.is_relative_to(legacy.PRODUCT.resolve()) and legacy.sha(path) == row['sha256'],
                    'LIVE_SOURCE_PIN_CHANGED')
        allowed = set()
        # Startup has no web receipt. Once present, admission verifies the full
        # web/callback lineage as well, while retaining its ledger checks below.
        verify_web = need_web or (self.deployment is Deployment.DEMO
                                 and Path(m['runtime_receipts']['web']).is_file())
        if self.deployment is Deployment.DEMO:
            from .callback_evidence import callback_callers
            approval = legacy.read(self.grant_root/'approval.json')
            web = legacy.read(m['runtime_receipts']['web']) if verify_web else None
            allowed.update(callback_callers(approval, web, require_running=verify_web))
        for row in m['retained_python']:
            path = Path(row['script']).resolve()
            require(path.is_relative_to(legacy.PRODUCT.resolve()) and
                    legacy.process_time(row['pid']) == legacy.iso_process_time(row['started_at_utc'])
                    and legacy.sha(path) == row['script_sha256'], 'LIVE_RETAINED_CALLER_CHANGED')
            allowed.add(row['pid'])
        for role, receipt in m['runtime_receipts'].items():
            if role == 'web' and not verify_web:
                continue
            value = legacy.read(receipt)
            require(legacy.process_time(value['pid']) == legacy.iso_process_time(value['started_at_utc']),
                    'LIVE_RUNTIME_PROCESS_CHANGED')
            require(value['manifest_sha256'] == legacy.sha(self.grant_root / 'manifest.json'),
                    'SESSION_RUNTIME_MANIFEST_CHANGED')
            if role == 'ai':
                require(value['pid'] == os.getpid() and value['role'] == 'engine' and value['paid'] is True,
                        'LIVE_SERIAL_RUNTIME_NOT_SELF')
                allowed.add(value['pid'])
            else:
                require(role == 'web' and value['mode'] == 'GUARDED_SHARED_LEDGER'
                        and value['composition'] == 'BGE_SERIAL_LIVE'
                        and value['session_phase'] == 'PINNED_CHAT'
                        and type(value['worker_flags']) is dict
                        and value['worker_flags'].keys() == CHAT_WORKER_FLAGS.keys()
                        and all(type(value['worker_flags'][k]) is bool and value['worker_flags'][k] is v
                                for k, v in CHAT_WORKER_FLAGS.items())
                        and Path(value['artifact']).resolve() == Path(m['files']['web_jar']['path']).resolve()
                        and value['sha256'].lower() == m['files']['web_jar']['sha256'].lower(),
                        'SESSION_WEB_ARTIFACT_OR_PHASE_CHANGED')
        require(set(legacy.python_processes()) == allowed, 'LIVE_UNREVIEWED_PYTHON_CALLER')
        pointer = self.control.pointer()
        pin, body = self._read_publication()
        require((pointer['active_version'], pointer['manifest_sha256'], pointer['revision']) ==
                (pin.generation, pin.manifest_sha256, pin.ai_revision), 'LIVE_CATALOG_CHANGED')
        proof_path = Path(m['catalog']['proof_path']).resolve()
        expected_path = self.deployment.artifact_root / pin.generation / m['catalog']['attempt'] / 'retrieval-proof-v3.json'
        require(proof_path == expected_path.resolve() and proof_path.read_bytes() == body, 'LIVE_PROOF_CHANGED')
        from .model_window import SessionModelWindow, read_model_permit
        read_model_permit(m['serial_model_permit'], m,
                          legacy.sha(self.grant_root / 'manifest.json'))
        permit = Path(m['serial_model_permit']).resolve()
        if need_product:
            require(self.product is not None and
                    getattr(self.product.artifacts, 'deployment', None) is self.deployment
                    and type(self.product.artifacts.window) is SessionModelWindow
                    and self.product.identity['reranker'] == m['bge_identity'] and self.product.ready(),
                    'SESSION_SERIAL_DEPLOYMENT_NOT_READY')
            require(permit == self.product.artifacts.window.path.resolve(), 'SESSION_MODEL_PERMIT_CHANGED')
        activation = self.grant_root / 'activation.json'
        now = datetime.now(timezone.utc)
        started = datetime.fromisoformat(legacy.read(activation)['activated_at']) if activation.exists() else now
        pin.check(pin, started, now, profile=self.profile)
        if not need_web:
            require(self.budget is not None, 'LIVE_BUDGET_EVIDENCE_REQUIRED')
            summary = self.budget.summary()
            require(not summary['unsafe_cost'] and not summary['paused'] and
                    all(legacy.amount(summary[k]) == 0 for k in ('unresolved_reserved_usd',
                        'branch_reserved_usd', 'historical_outside_policy_usd')), 'LIVE_LEDGER_DRAIN_REQUIRED')
            # Initial activation must fit the full grant. Admission afterwards
            # does not demand a fresh full .09 allowance after every paid turn.
            if not activation.exists():
                require(legacy.amount(summary['available_usd']) >= self.profile.usd and
                        summary['claims'] + self.profile.posts <= summary['max_requests'], 'LIVE_STANDING_CAP_NOT_READY')
