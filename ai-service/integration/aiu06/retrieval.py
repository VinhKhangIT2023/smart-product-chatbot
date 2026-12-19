"""P6-A: immutable v3 attestation around the unchanged AIU-03 v2 base."""
from copy import deepcopy
from decimal import Decimal, InvalidOperation
import hashlib
import json
import math
from pathlib import Path
import shutil
import stat
import tempfile
import time
from uuid import uuid4
from aiu03.retrieval import CompactArtifacts, sha, write_json
from aiu03.vendor.product_profiles import compact_profile
from src.catalog_artifacts import artifact_path, digest_json
from src.catalog_validation import raw_json
from aiu04.retrieval import RetrievalError, VerifiedRanker
from .bge import CONFIG, MAX_DOCUMENTS, RUNTIME_VERSION, GRAPH_FILES

MODEL = 'BAAI/bge-reranker-v2-m3'
REVISION = '953dc6f6f85a1b2dbfca4c34a2796e7dde08d41e'
RANK_CONFIG = dict(CONFIG, backend='onnxruntime',runtime_version=RUNTIME_VERSION,
                   graph_files_sha256={name:item['sha256'] for name,item in GRAPH_FILES.items()},
                   inter_op_threads=1,execution_mode='SEQUENTIAL',optimization='ALL',
                   candidates=MAX_DOCUMENTS, audit_top_k=12, card_top_k=5,
                   profile='compact_profile', ranking_mode='hybrid_bge', tie_break='product_id')


def require(condition, code):
    if not condition:
        raise RetrievalError(code)


def code_hashes():
    root = Path(__file__).parent
    paths={name:root/name for name in ('retrieval.py','bge.py','bge-model-files.json','bge-onnx-files.json','worker.py','worker_client.py')}
    paths['scripts/aiu06_bge_worker.py']=root.parents[1]/'scripts/aiu06_bge_worker.py'
    return {name:sha(path) for name,path in paths.items()}


def pinned_model_digest(model_files):
    require(isinstance(model_files, dict) and set(model_files) == {
        'config.json', 'model.safetensors', 'sentencepiece.bpe.model',
        'special_tokens_map.json', 'tokenizer.json', 'tokenizer_config.json'}, 'BGE_MODEL_FILE_COVERAGE')
    expected=json.loads((Path(__file__).parent/'bge-model-files.json').read_text(encoding='utf-8'))
    require(model_files == expected, 'BGE_MODEL_PIN_MISMATCH')
    return digest_json(model_files)


def score(worker, text, documents, deadline, clock=time.monotonic):
    require(worker.ready(), 'RERANKER_NOT_READY')
    remaining = deadline - clock()
    require(remaining > 0, 'RERANKER_DEADLINE')
    require(0 < len(documents) <= MAX_DOCUMENTS, 'RERANKER_BATCH_BOUND')
    values = worker.score(text, documents, timeout=min(40, remaining))
    require(clock() < deadline, 'RERANKER_DEADLINE')
    require(isinstance(values, list) and len(values) == len(documents) and all(
        type(value) in (int, float) and math.isfinite(value) for value in values), 'RERANKER_RESULT_INVALID')
    return values


def artifact_files(path):
    """Hash regular frozen files without opening SQLite/Chroma on the source."""
    result = {}
    for item in sorted(path.rglob('*')):
        attributes = getattr(item.lstat(), 'st_file_attributes', 0)
        require(not item.is_symlink() and not attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT,
                'BGE_CACHE_LINK_FORBIDDEN')
        if item.is_file():
            require(not item.name.endswith(('-wal', '-journal', '-shm')), 'BGE_CACHE_SOURCE_NOT_FROZEN')
            result[item.relative_to(path).as_posix()] = sha(item)
    return result


def snapshot_artifact(root, version, attempt, destination):
    """Chroma PersistentClient writes acquire_write even for read/query calls.

    Give the unchanged verifier/matcher a private physical copy. Identity refs
    stay version/attempt scoped; the retained source is only read as raw bytes.
    The caller owns destination and retains it until its Chroma process exits.
    """
    source = artifact_path(root, version, attempt)
    target = artifact_path(destination, version, attempt)
    before = artifact_files(source)
    require(bool(before), 'BGE_CACHE_SOURCE_EMPTY')
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(source, target)
    require(artifact_files(source) == before and artifact_files(target) == before,
            'BGE_CACHE_SNAPSHOT_CHANGED')
    return target


def rebind_base(source, root, version, attempt, manifest):
    """Copy validated semantic content; issue new v1/v2 refs, never old v3."""
    before = artifact_files(source)
    target = artifact_path(root, version, attempt)
    target.mkdir(parents=True, exist_ok=False)
    for name in ('products', 'categories'):
        shutil.copytree(source / name, target / name)
    for name in ('profiles.json', 'vectors.npy', 'lexical.json'):
        shutil.copyfile(source / name, target / name)
    base = json.loads((source / 'proof.json').read_bytes())
    base.update(version=version, job_id=manifest.job_id, manifest_sha256=manifest.sha256,
                chunk_hashes=list(manifest.chunks))
    for name, key in (('products', 'product_index'), ('categories', 'category_index')):
        base[key].update(ref=f'catalog:{version}/{attempt}/{name}',
                         encoded_vectors=0, reused_vectors=base[key]['count'])
    write_json(target / 'proof.json', base)
    retrieval = json.loads((source / 'retrieval-proof.json').read_bytes())['retrieval']
    retrieval.update(ref=f'catalog:{version}/{attempt}/compact', encoded_vectors=0,
                     reused_vectors=retrieval['count'])
    proof = dict(base, proof_schema_version='catalog-proof-v2',
                 base_proof_sha256=sha(target / 'proof.json'), retrieval=retrieval)
    write_json(target / 'retrieval-proof.json', proof)
    require(artifact_files(source) == before, 'BGE_CACHE_SOURCE_CHANGED')
    # Check every copied data/index file; identity JSON above is intentionally new.
    require(all(sha(target / name) == value for name, value in before.items()
                if name.startswith(('products/', 'categories/')) or name in ('profiles.json', 'vectors.npy', 'lexical.json')),
            'BGE_CACHE_COPY_CHANGED')
    return (target / 'retrieval-proof.json').read_bytes()


class VersionedCompactArtifacts(CompactArtifacts):
    """Reuse verified v2 base vectors when an active generation has v3 proof.

    The unchanged CPU class expects a v2 proof. Delegate v3 through the full BGE
    verifier, which then verifies its immutable v2 base via this class normally.
    """
    def __init__(self,*args,prepared_root=None,workspace_root=None,**kwargs):
        super().__init__(*args,**kwargs)
        self._verify_v3=None
        self.prepared_root=prepared_root
        self.workspace_root=workspace_root

    def bind_v3(self,verify):
        require(self._verify_v3 is None,'BGE_VERIFIER_ALREADY_BOUND')
        self._verify_v3=verify

    def build(self, version, attempt, manifest, products):
        builder = _BuildCacheArtifacts(self.root, self.store, self.model, self.model_files,
                                       prepared_root=self.prepared_root,workspace_root=self.workspace_root)
        return builder.build(version, attempt, manifest, products)

    def verify(self,version,attempt,body):
        if raw_json(body).get('proof_schema_version')=='catalog-proof-v3':
            require(self._verify_v3 is not None,'BGE_VERIFIER_NOT_BOUND')
            return self._verify_v3(version,attempt,body)
        return super().verify(version,attempt,body)


class _BuildCacheArtifacts(CompactArtifacts):
    """Verify previous base vectors independently of historical reranker pins.

    Used only by the builder: a code-only BGE change must not invalidate the
    immutable MiniLM cache. Runtime v3 readers still verify the full reranker.
    """
    def __init__(self, *args, prepared_root=None, workspace_root=None, reuse_only=False, **kwargs):
        super().__init__(*args, **kwargs)
        self.prepared_root = None if prepared_root is None else Path(prepared_root)
        self.workspace_root = workspace_root
        self.reuse_only = reuse_only

    def build(self, version, attempt, manifest, products):
        from src.catalog_control import CatalogControl
        with self.lock:
            control = CatalogControl(self.store)
            pointer = control.pointer()
            active = pointer['active_version']
            if self.prepared_root is not None:
                # Prepared offline, then bound to the real lease attempt here.
                # Stale source, catalog, parent publication or file bytes fail
                # closed; do not silently do an expensive build beside BGE.
                receipt = raw_json((self.prepared_root / 'prepared.json').read_bytes())
                record, parent_attempt = control.proof_record(active)
                require(receipt['version'] == version and receipt['manifest_sha256'] == manifest.sha256 and
                        receipt['job_id'] == manifest.job_id and receipt['parent_pointer'] == pointer and
                        receipt['parent_attempt'] == parent_attempt and
                        receipt['parent_proof_sha256'] == hashlib.sha256(record['proof_body']).hexdigest() and
                        receipt['code_sha256'] == code_hashes() and
                        receipt['model_files_sha256'] == digest_json(self.model_files), 'BGE_PREPARED_BINDING_CHANGED')
                source = artifact_path(self.prepared_root, version, receipt['attempt'])
                require(artifact_files(source) == receipt['files'], 'BGE_PREPARED_FILES_CHANGED')
            else:
                if active is None:
                    require(not self.reuse_only, 'BGE_REUSE_PARENT_REQUIRED')
                    return super().build(version, attempt, manifest, products)
                old_manifest, old_products = self.store.snapshot(active)
                same = (manifest.schema_version == old_manifest.schema_version and manifest.fx == old_manifest.fx and
                        sorted(manifest.taxonomy, key=lambda c: c.id) == sorted(old_manifest.taxonomy, key=lambda c: c.id) and
                        sorted(products, key=lambda p: p.id) == sorted(old_products, key=lambda p: p.id))
                if not same:
                    require(not self.reuse_only, 'BGE_REUSE_INPUT_CHANGED_NO_REEMBED')
                    return super().build(version, attempt, manifest, products)
                record, parent_attempt = control.proof_record(active)
                self.verify(active, parent_attempt, record['proof_body'])
                require(control.pointer() == pointer, 'BGE_CACHE_PARENT_CHANGED')
                source = artifact_path(self.root, active, parent_attempt)
            body = rebind_base(source, self.root, version, attempt, manifest)
            self.verify(version, attempt, body)
            require(control.pointer() == pointer, 'BGE_CACHE_PARENT_CHANGED')
            return body

    def prepare(self, version, manifest, products, destination):
        """Filesystem-only preparation: no BGE, SQL writes or v3 proof."""
        from src.catalog_control import CatalogControl
        destination = Path(destination)
        destination.mkdir(parents=True, exist_ok=False)
        control = CatalogControl(self.store)
        pointer = control.pointer()
        record, parent_attempt = control.proof_record(pointer['active_version'])
        attempt = str(uuid4())
        # Build into the isolated root with a verified copy of its parent.
        snapshot_artifact(self.root, pointer['active_version'], parent_attempt, destination)
        cache = _BuildCacheArtifacts(destination, self.store, self.model, self.model_files,
                                    workspace_root=self.workspace_root,reuse_only=self.reuse_only)
        body = cache.build(version, attempt, manifest, products)
        require(control.pointer() == pointer, 'BGE_CACHE_PARENT_CHANGED')
        receipt = dict(version=version, attempt=attempt, manifest_sha256=manifest.sha256, job_id=manifest.job_id,
                       parent_pointer=pointer, parent_attempt=parent_attempt,
                       parent_proof_sha256=hashlib.sha256(record['proof_body']).hexdigest(), code_sha256=code_hashes(),
                       model_files_sha256=digest_json(self.model_files),
                       proof_sha256=hashlib.sha256(body).hexdigest(), files=artifact_files(artifact_path(destination, version, attempt)))
        write_json(destination / 'prepared.json', receipt)
        return receipt

    def verify(self, version, attempt, body):
        # The verifier itself is unchanged. Chroma may mutate only this private
        # copy, never the source snapshot or published/frozen attempt.
        # A short explicit directory keeps UUID/index paths below Windows
        # MAX_PATH, even when the operator's run label and TEMP are longer.
        if self.workspace_root is not None:
            Path(self.workspace_root).mkdir(parents=True, exist_ok=True)
        workspace = Path(tempfile.mkdtemp(prefix='bv-',dir=self.workspace_root))
        path = snapshot_artifact(self.root, version, attempt, workspace)
        if raw_json(body).get('proof_schema_version') == 'catalog-proof-v3':
            require((path / 'retrieval-proof-v3.json').read_bytes() == body, 'BGE_CACHE_PROOF_FILE_CHANGED')
            base_body = (path / 'retrieval-proof.json').read_bytes()
            require(raw_json(body)['base_retrieval_proof_sha256'] == hashlib.sha256(base_body).hexdigest(), 'BGE_CACHE_BASE_BINDING')
            body = base_body
        return CompactArtifacts(workspace, self.store, self.model, self.model_files).verify(version, attempt, body)


class BgeArtifacts:
    """Build only in a fresh attempt; never replace or mutate frozen v2 bytes."""
    def __init__(self, base, worker, model_files, verify_model_files):
        self.base, self.worker = base, worker
        self.model_files = deepcopy(model_files)
        self.model_digest = pinned_model_digest(model_files)
        self.verify_model_files = verify_model_files
        if isinstance(base,VersionedCompactArtifacts):base.bind_v3(self.verify)

    def build(self, version, attempt, manifest, products):
        require(self.worker.ready(), 'RERANKER_NOT_READY')
        base_body = self.base.build(version, attempt, manifest, products)
        raw_json(base_body)  # Reject duplicate/non-finite fields before cloning.
        # The strict catalog reader uses Decimal for diagnostic JSON numbers.
        # Clone the already verified bytes into JSON-native values for the
        # unchanged serializer; money stays integer VND / string source USD.
        # verify() reads both proofs strictly again and compares every field.
        proof = json.loads(base_body)
        path = artifact_path(self.base.root, version, attempt)
        profiles = json.loads((path / 'profiles.json').read_text(encoding='utf-8'))
        selected = profiles[:min(5, len(profiles))]
        values = score(self.worker, 'coffee mug', [p['text'] for p in selected], time.monotonic() + 40) if selected else []
        proof.update(proof_schema_version='catalog-proof-v3', base_retrieval_proof_sha256=hashlib.sha256(base_body).hexdigest(),
            reranker=dict(ref=f'catalog:{version}/{attempt}/reranker', model=MODEL, revision=REVISION,
                model_files_sha256=self.model_digest, code_sha256=code_hashes(), config=RANK_CONFIG,
                full_readback='PASS', query=dict(outcome='PASS' if selected else 'EMPTY',
                    ids=[p['product_id'] for p in selected], scores=[format(value,'.17g') for value in values],
                    order=[selected[i]['product_id'] for i in sorted(range(len(values)), key=lambda i: (-values[i], selected[i]['product_id']))])))
        write_json(path / 'retrieval-proof-v3.json', proof)
        body = (path / 'retrieval-proof-v3.json').read_bytes()
        self.verify(version, attempt, body)
        return body

    def verify(self, version, attempt, body):
        path = artifact_path(self.base.root, version, attempt)
        require((path / 'retrieval-proof-v3.json').read_bytes() == body, 'BGE_PROOF_FILE_CHANGED')
        require(isinstance(body,bytes) and len(body)<=1024*1024,'BGE_PROOF_BODY_BOUND')
        proof = raw_json(body)
        base_body = (path / 'retrieval-proof.json').read_bytes()
        base = raw_json(base_body)
        require(set(proof) == set(base) | {'base_retrieval_proof_sha256', 'reranker'} and
                proof['proof_schema_version'] == 'catalog-proof-v3' and
                proof['base_retrieval_proof_sha256'] == hashlib.sha256(base_body).hexdigest(), 'BGE_BASE_PROOF_BINDING')
        require(all(proof[key] == value for key, value in base.items() if key != 'proof_schema_version'), 'BGE_BASE_PROOF_CHANGED')
        profiles, vectors, lexical = self.base.verify(version, attempt, base_body)
        require(self.verify_model_files() == self.model_files, 'BGE_MODEL_FILES_CHANGED')
        reranker = proof['reranker']
        require(set(reranker) == {'ref', 'model', 'revision', 'model_files_sha256', 'code_sha256', 'config', 'full_readback', 'query'}, 'BGE_PROOF_FIELDS')
        expected = dict(ref=f'catalog:{version}/{attempt}/reranker', model=MODEL, revision=REVISION,
            model_files_sha256=self.model_digest, code_sha256=code_hashes(), config=RANK_CONFIG, full_readback='PASS')
        require(all(reranker[key] == value for key, value in expected.items()), 'BGE_PROOF_PINS_CHANGED')
        query = reranker['query']; ids = [p['product_id'] for p in profiles[:min(5, len(profiles))]]
        require(isinstance(query, dict) and set(query) == {'outcome', 'ids', 'scores', 'order'} and
                query['outcome'] == ('PASS' if ids else 'EMPTY') and query['ids'] == ids, 'BGE_PROOF_QUERY_INVALID')
        values = query['scores']
        require(isinstance(values, list) and len(values) == len(ids), 'BGE_PROOF_SCORE_INVALID')
        try:
            require(all(isinstance(v,str) and 0<len(v)<=64 and Decimal(v).is_finite() for v in values), 'BGE_PROOF_SCORE_INVALID')
            numbers=[Decimal(v) for v in values]
        except InvalidOperation:raise RetrievalError('BGE_PROOF_SCORE_INVALID') from None
        require(query['order'] == [ids[i] for i in sorted(range(len(ids)), key=lambda i: (-numbers[i], ids[i]))], 'BGE_PROOF_ORDER_INVALID')
        require(self.worker.ready(), 'RERANKER_NOT_READY')
        return profiles, vectors, lexical


class BgeRanker:
    engine_version = 'aiu06-bge-v1'
    ranking_mode = 'hybrid_bge'
    bge_enabled = True

    def __init__(self, query, artifacts, attempt, proof_body, *, clock=time.monotonic):
        self.query, self.artifacts, self.attempt, self.proof_body, self.clock = query, artifacts, attempt, proof_body, clock
        artifacts.verify(query.version, attempt, proof_body)
        proof = raw_json(proof_body)
        base_body = (artifact_path(artifacts.base.root, query.version, attempt) / 'retrieval-proof.json').read_bytes()
        self.base = VerifiedRanker(query, artifacts.base, attempt, base_body)
        self.identity = dict(self.base.identity, artifact_ref=proof['reranker']['ref'],
            proof_sha256=hashlib.sha256(proof_body).hexdigest(), base_retrieval_proof_sha256=proof['base_retrieval_proof_sha256'],
            reranker={key: proof['reranker'][key] for key in ('model', 'revision', 'model_files_sha256', 'code_sha256', 'config')})

    def __call__(self, candidates, modes, text, *, deadline, top_k=12):
        require(type(top_k) is int and 1 <= top_k <= 12, 'BGE_TOP_K_BOUND')
        require(self.clock() < deadline, 'RETRIEVAL_DEADLINE')
        self.artifacts.verify(self.query.version, self.attempt, self.proof_body)
        rows = self.base(candidates, modes, text, deadline=deadline, top_k=RANK_CONFIG['candidates'])
        if not rows:
            return []
        ids = [row['product_id'] for row in rows]
        allowed = {row['product_id'] for row in candidates}
        require(len(set(ids)) == len(ids) and set(ids) <= allowed and len(ids) <= RANK_CONFIG['candidates'], 'BGE_CANDIDATE_ID_INVALID')
        current = {row['product_id']: row for row in self.query.details(ids, modes)}
        require(set(current) == set(ids), 'BGE_ELIGIBILITY_CHANGED')
        rows = [current[product_id] for product_id in ids]
        documents = [compact_profile(row) for row in rows]
        require(all(0 < len(document) <= 6000 for document in documents), 'BGE_PROFILE_BOUND')
        values = score(self.artifacts.worker, text, documents, deadline, self.clock)
        ordered = [ids[i] for i in sorted(range(len(ids)), key=lambda i: (-values[i], ids[i]))[:top_k]]
        current = {row['product_id']: row for row in self.query.details(ids, modes)}
        require(set(current) == set(ids) and all(current[row['product_id']] == row for row in rows), 'BGE_FACTS_CHANGED_DURING_SCORE')
        require(self.clock() < deadline, 'RETRIEVAL_DEADLINE')
        return [dict(current[product_id], _ranking_mode='hybrid_bge') for product_id in ordered]
