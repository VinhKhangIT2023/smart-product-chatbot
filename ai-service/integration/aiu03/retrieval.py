"""Generation-scoped compact MiniLM + BM25/RRF. No globals/model autoload.

The v1 Chroma proof remains immutable auxiliary evidence. The new v2 identity
adds every compact ranking input; published artifacts are never overwritten.
"""
from collections import Counter
import hashlib
import json
from pathlib import Path
from threading import RLock

import numpy as np
from src.catalog_artifacts import (MODEL_VERSION, artifact_path, build_artifact,
                                   digest_json, verify_artifact)
from src.catalog_control import CatalogControl
from src.catalog_validation import raw_json, require
from .vendor.product_profiles import compact_profile, embedding_profile, tokens

CONFIG = dict(profile_version='compact-v32-128', max_tokens=128, dimension=384,
              dtype='float32-le', normalized=True, model_version=MODEL_VERSION,
              lexical='bm25', k1='1.2', b='0.75', rrf_k=60, fusion_window=100,
              ranking_mode='hybrid_rrf', reranker='OFF_D3a_A')
FILES = ('profiles.json', 'vectors.npy', 'lexical.json')
STOP = set('a an the for of with and in on to by is it cho toi minh can tim mua san pham xem luon khong hoi them'.split())


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def code_hashes():
    root = Path(__file__).parent
    return {name: sha(root/name) for name in ('retrieval.py', 'query.py', 'vendor/product_profiles.py',
            'vendor/material_mapper.py', 'vendor/query_constraints.py', 'vendor/size_normalization.py', 'vendor/catalog_guard.py')}


def profile_rows(products, model):
    rows = []
    for p in sorted(products, key=lambda p: p.id):
        dense = embedding_profile(p.attributes, model.tokenizer, 128)
        require(len(model.tokenizer.encode(dense)) <= 128, 'CATALOG_COMPACT_TOKEN_LIMIT')
        rows.append(dict(product_id=p.id, content_revision=p.revision, category_id=p.category_id,
                         text=compact_profile(p.attributes), embedding_text=dense,
                         embedding_text_sha256=hashlib.sha256(dense.encode()).hexdigest()))
    return rows


def lexical_rows(profiles):
    return [dict(product_id=p['product_id'], terms=dict(sorted(Counter(tokens(p['text'])).items()))) for p in profiles]


def write_json(path, value):
    with path.open('x', encoding='utf-8') as stream:
        json.dump(value, stream, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False)


class CompactArtifacts:
    def __init__(self, root, store, model, model_files):
        self.root, self.store, self.model = Path(root), store, model
        self.model_files = model_files
        self.lock = RLock()

    def build(self, version, attempt, manifest, products):
        with self.lock:
            previous = None
            control = CatalogControl(self.store)
            active = control.pointer()['active_version']
            if active is not None:
                record, old_attempt = control.proof_record(active)
                previous = self.verify(active, old_attempt, record['proof_body'])
            path, proof = build_artifact(self.root, version, manifest, products, self.model, attempt=attempt)
            profiles = profile_rows(products, self.model)
            vectors = np.empty((len(profiles), 384), dtype='<f4')
            cached = {} if previous is None else {p['product_id']: (p, v) for p, v in zip(previous[0], previous[1], strict=True)}
            missing, reused = [], 0
            for i, p in enumerate(profiles):
                old = cached.get(p['product_id'])
                if old is not None and old[0]['embedding_text'] == p['embedding_text']:
                    vectors[i] = old[1]; reused += 1
                else: missing.append(i)
            if missing:
                encoded = np.asarray(self.model.encode([profiles[i]['embedding_text'] for i in missing],
                    normalize_embeddings=True, batch_size=32, show_progress_bar=False), dtype='<f4')
                require(encoded.shape == (len(missing),384), 'CATALOG_COMPACT_VECTOR_SHAPE')
                for i, vector in zip(missing, encoded, strict=True): vectors[i] = vector
            require(np.isfinite(vectors).all() and np.allclose(np.linalg.norm(vectors, axis=1), 1, atol=1e-5), 'CATALOG_COMPACT_VECTOR_INVALID')
            write_json(path/'profiles.json', profiles)
            with (path/'vectors.npy').open('xb') as stream: np.save(stream, vectors, allow_pickle=False)
            write_json(path/'lexical.json', lexical_rows(profiles))
            proof.update(proof_schema_version='catalog-proof-v2', base_proof_sha256=sha(path/'proof.json'),
                retrieval=dict(ref=f'catalog:{version}/{attempt}/compact', count=len(products),
                    catalog_sha256=proof['catalog']['sha256'], taxonomy_sha256=proof['taxonomy']['sha256'],
                    config=CONFIG, code_sha256=code_hashes(), model_files_sha256=digest_json(self.model_files),
                    files={name: sha(path/name) for name in FILES},
                    id_revision_sha256=digest_json([[p.id,p.revision,p.category_id] for p in sorted(products,key=lambda p:p.id)]),
                    encoded_vectors=len(missing), reused_vectors=reused,
                    full_readback='PASS', query=dict(outcome='PENDING', ids=[])))
            # Query the actual persisted vectors/lexical file before issuing proof.
            lexical = json.loads((path/'lexical.json').read_text(encoding='utf-8'))
            persisted = np.load(path/'vectors.npy', allow_pickle=False)
            ids = [p['product_id'] for p in profiles]
            ordered = rank_ids(ids, profiles, persisted, lexical, self.model, 'coffee mug', min(5,len(ids))) if ids else []
            proof['retrieval']['query'] = dict(outcome='PASS' if ids else 'EMPTY', ids=ordered)
            write_json(path/'retrieval-proof.json', proof)
            body = (path/'retrieval-proof.json').read_bytes()
            self.verify(version, attempt, body)
            return body

    def verify(self, version, attempt, body):
        with self.lock:
            path = artifact_path(self.root, version, attempt)
            require((path/'retrieval-proof.json').read_bytes() == body, 'CATALOG_COMPACT_PROOF_FILE_CHANGED')
            proof = raw_json(body)
            manifest, products = self.store.snapshot(version)
            base, _ = verify_artifact(self.root, version, attempt, manifest, products, self.model)
            require(proof['proof_schema_version'] == 'catalog-proof-v2' and proof['base_proof_sha256'] == sha(path/'proof.json'), 'CATALOG_COMPACT_PROOF_IDENTITY')
            for key, value in base.items():
                if key != 'proof_schema_version': require(proof[key] == value, 'CATALOG_COMPACT_BASE_PROOF_MISMATCH')
            r = proof['retrieval']
            require((r['ref'], r['count'], r['catalog_sha256'], r['taxonomy_sha256'], r['config'], r['code_sha256'], r['model_files_sha256']) ==
                    (f'catalog:{version}/{attempt}/compact', len(products), base['catalog']['sha256'], base['taxonomy']['sha256'], CONFIG, code_hashes(), digest_json(self.model_files)), 'CATALOG_COMPACT_BINDING_MISMATCH')
            require(set(r['files']) == set(FILES) and all(sha(path/name) == r['files'][name] for name in FILES), 'CATALOG_COMPACT_FILE_HASH_MISMATCH')
            profiles = json.loads((path/'profiles.json').read_text(encoding='utf-8'))
            require(profiles == profile_rows(products, self.model), 'CATALOG_COMPACT_PROFILE_MISMATCH')
            require(r['id_revision_sha256'] == digest_json([[p.id,p.revision,p.category_id] for p in sorted(products,key=lambda p:p.id)]), 'CATALOG_COMPACT_REVISION_MISMATCH')
            vectors = np.load(path/'vectors.npy', allow_pickle=False)
            require(vectors.dtype == np.dtype('<f4') and vectors.shape == (len(products),384) and np.isfinite(vectors).all() and
                    np.allclose(np.linalg.norm(vectors,axis=1),1,atol=1e-5), 'CATALOG_COMPACT_VECTOR_INVALID')
            lexical = json.loads((path/'lexical.json').read_text(encoding='utf-8'))
            require(lexical == lexical_rows(profiles), 'CATALOG_COMPACT_LEXICAL_MISMATCH')
            ids = [p['product_id'] for p in profiles]
            ordered = rank_ids(ids, profiles, vectors, lexical, self.model, 'coffee mug', min(5,len(ids))) if ids else []
            require(r['full_readback'] == 'PASS' and r['query'] == dict(outcome='PASS' if ids else 'EMPTY',ids=ordered), 'CATALOG_COMPACT_QUERY_MISMATCH')
            return profiles, vectors, lexical


def rank_ids(candidate_ids, profiles, vectors, lexical, model, query, top_k):
    lookup = {p['product_id']: i for i,p in enumerate(profiles)}
    require(len(set(candidate_ids)) == len(candidate_ids) and all(i in lookup for i in candidate_ids), 'CATALOG_COMPACT_CANDIDATE_ID_INVALID')
    positions = np.asarray([lookup[i] for i in candidate_ids], dtype=int)
    vector = np.asarray(model.encode(query, normalize_embeddings=True), dtype='<f4')
    require(vector.shape == (384,) and np.isfinite(vector).all(), 'CATALOG_COMPACT_QUERY_VECTOR_INVALID')
    dense = vectors[positions] @ vector
    counts = [r['terms'] for r in lexical]
    lengths = np.array([sum(c.values()) for c in counts])
    average = float(np.mean(lengths)) if len(lengths) else 0
    scores = np.zeros(len(profiles))
    if average > 0:
        norm = 1.2*(.25+.75*lengths/average)
        for word in set(tokens(query))-STOP:
            tf = np.array([c.get(word,0) for c in counts])
            df = int(np.count_nonzero(tf))
            if df: scores += np.log(1+(len(profiles)-df+.5)/(df+.5))*(tf*2.2)/(tf+norm)
    fusion = np.zeros(len(candidate_ids))
    for values in (dense, scores[positions]):
        for rank_no, i in enumerate(np.argsort(-values,kind='stable')[:100],1):
            if values[i] > 0: fusion[i] += 1/(60+rank_no)
    return [candidate_ids[i] for i in sorted(range(len(candidate_ids)),key=lambda i:(-fusion[i],candidate_ids[i]))[:top_k]]


def rank(query_view, artifacts, attempt, proof_body, candidates, modes, text, top_k=5):
    # Re-read authoritative facts and recheck FX at ranking time. Caller prices,
    # missing IDs and stale eligibility cannot survive by riding an old row.
    from src.catalog_validation import integer
    integer(top_k, 1, 100)
    ids = [r['product_id'] for r in candidates]
    require(all(i in query_view.products for i in ids), 'CATALOG_CANDIDATE_ID_OUTSIDE_GENERATION')
    rows = {p['product_id']:p for p in query_view.details(ids,modes)}
    if not rows: return []
    profiles, vectors, lexical = artifacts.verify(query_view.version,attempt,proof_body)
    with artifacts.lock:
        selected = rank_ids(sorted(rows),profiles,vectors,lexical,artifacts.model,text,top_k)
    return [dict(rows[i],_ranking_mode='hybrid_rrf') for i in selected]
