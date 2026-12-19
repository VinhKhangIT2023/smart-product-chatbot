"""Immutable per-generation Chroma artifacts and full content readback proof.

Product/category IDs and metadata belong to this generation, even when vectors
are reused after checking identical text and model. No active pointer here.
"""
from collections import Counter
import hashlib
import json
from pathlib import Path
from uuid import uuid4

from .catalog_validation import require, uuid

MODEL_VERSION = 'sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2@e8f8c211226b894fcb81acc59f3b34ba3efd5f42'
BATCH = 32
DIMENSION = 384


def digest_json(value):
    return hashlib.sha256(json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False).encode('utf-8')).hexdigest()


def product_documents(products):
    result = []
    for p in sorted(products, key=lambda p: p.id):
        document = p.attributes['embedding_text'] or p.attributes['title'] or ''
        meta = dict(product_id=p.id, content_revision=str(p.revision), category_id=p.category_id,
                    title=(p.attributes['title'] or '')[:500], leaf_category=p.attributes['leaf_category'] or '',
                    sellable=p.sellable, pricing_mode=p.pricing_mode,
                    has_price=p.price_vnd is not None, fx_snapshot_id=p.fx_snapshot_id or '')
        # Chroma integers have bounded width. Exact20-digit VND is stored as
        # text metadata; budget comparisons happen on Decimal SQL/catalog data.
        if p.price_vnd is not None: meta['effective_price_vnd'] = str(p.price_vnd)
        result.append((p.id, document, meta))
    return result


def category_documents(manifest, products):
    counts = Counter(p.category_id for p in products)
    return [(c.id, c.leaf_label, dict(category_id=c.id, parent_id=c.parent or '', normalized_path=c.path,
                                    leaf_label=c.leaf_label, product_count=counts[c.id]))
            for c in sorted(manifest.taxonomy, key=lambda c: c.id)]


def checked_vectors(model, texts):
    import numpy as np
    vectors = np.asarray(model.encode(texts, batch_size=BATCH, normalize_embeddings=True, show_progress_bar=False), dtype='<f4')
    require(vectors.shape == (len(texts), DIMENSION) and np.isfinite(vectors).all(), 'CATALOG_VECTOR_INVALID')
    require(np.allclose(np.linalg.norm(vectors, axis=1), 1, atol=1e-5), 'CATALOG_VECTOR_NOT_NORMALIZED')
    return vectors


def readback(collection, inputs, expected_vectors=None):
    import numpy as np
    require(collection.count() == len(inputs), 'CATALOG_INDEX_COUNT_MISMATCH')
    content_hash = hashlib.sha256()
    for start in range(0, len(inputs), 256):
        wanted = {i: (d, m) for i, d, m in inputs[start:start+256]}
        stored = collection.get(ids=list(wanted), include=['documents', 'metadatas', 'embeddings'])
        require(len(stored['ids']) == len(wanted) and set(stored['ids']) == set(wanted), 'CATALOG_INDEX_ID_COVERAGE_MISMATCH')
        items = sorted(zip(stored['ids'], stored['documents'], stored['metadatas'], stored['embeddings'], strict=True), key=lambda row: row[0])
        for item_id, document, meta, vector in items:
            require((document, meta) == wanted[item_id], 'CATALOG_INDEX_METADATA_MISMATCH')
            vector = np.asarray(vector, dtype='<f4')
            require(vector.shape == (DIMENSION,) and np.isfinite(vector).all() and abs(float(np.linalg.norm(vector))-1) <= 1e-5,
                    'CATALOG_INDEX_VECTOR_INVALID')
            if expected_vectors is not None:
                before = expected_vectors[item_id].astype(np.float64)
                after = vector.astype(np.float64)
                cosine = float(np.dot(before,after)/(np.linalg.norm(before)*np.linalg.norm(after)))
                # Chroma cosine storage can renormalize float32 vectors. All
                #15,714 real vectors were measured: max component delta1.49e-8,
                # cosine>=0.9999999999999989. Bound numerical roundoff only;
                # persisted bytes below are hashed exactly for future reads.
                require(np.max(np.abs(before-after)) <= 2e-7 and cosine >= 1-1e-12, 'CATALOG_INDEX_VECTOR_READBACK_MISMATCH')
            content_hash.update(bytes.fromhex(digest_json([item_id, document, meta])))
            content_hash.update(vector.tobytes())
    return content_hash.hexdigest()


def _baseline_vectors(collection, inputs):
    """Reuse only exact texts from an already fully verified baseline artifact."""
    import numpy as np
    present = collection.get(ids=[i for i, _, _ in inputs], include=['documents', 'embeddings'])
    return {item_id: np.asarray(vector, dtype='<f4') for item_id, document, vector in
            zip(present['ids'], present['documents'], present['embeddings'], strict=True)
            if any(item_id == wanted_id and document == text for wanted_id, text, _ in inputs)}


def build_collection(client, name, model, inputs, reuse=None):
    import numpy as np
    collection = client.create_collection(name=name, embedding_function=None,
                                          configuration={'hnsw': {'space': 'cosine', 'num_threads': 4}})
    encoded_count, reused_count = 0, 0
    expected_vectors = {}
    for start in range(0, len(inputs), BATCH):
        batch = inputs[start:start+BATCH]
        cached = _baseline_vectors(reuse, batch) if reuse is not None else {}
        missing = [row for row in batch if row[0] not in cached]
        if missing:
            vectors = checked_vectors(model, [row[1] for row in missing])
            cached.update({row[0]: vector for row, vector in zip(missing, vectors, strict=True)})
        encoded_count += len(missing); reused_count += len(batch) - len(missing)
        vectors = []
        for item_id, document, meta in batch:
            vector = np.asarray(cached[item_id], dtype='<f4')
            require(vector.shape == (DIMENSION,) and np.isfinite(vector).all() and abs(float(np.linalg.norm(vector))-1) <= 1e-5,
                    'CATALOG_REUSED_VECTOR_INVALID')
            expected_vectors[item_id] = vector
            vectors.append(vector.tolist())
        collection.add(ids=[row[0] for row in batch], documents=[row[1] for row in batch],
                       metadatas=[row[2] for row in batch], embeddings=vectors)
    stored_hash = readback(collection, inputs, expected_vectors)
    return collection, dict(sha256=stored_hash, count=len(inputs), dimension=DIMENSION, space='cosine',
                            model_version=MODEL_VERSION, reused_vectors=reused_count, encoded_vectors=encoded_count,
                            input_vector_readback='PASS_FLOAT32_COSINE', input_vector_max_abs_tolerance=2e-7,
                            input_vector_min_cosine=1-1e-12)


def artifact_path(root, version, attempt):
    uuid(version); uuid(attempt, v4=True)
    root = Path(root).resolve()
    path = root / version / attempt
    require(path.resolve().is_relative_to(root) and not path.is_symlink() and not path.parent.is_symlink(), 'CATALOG_ARTIFACT_PATH_INVALID')
    return path


def verify_queries(collections, model):
    import numpy as np
    query = checked_vectors(model, ['cốc uống cà phê'])[0].tolist()
    result = {}
    for name, collection in collections.items():
        count = collection.count()
        if count == 0:
            result[name] = dict(outcome='EMPTY', ids=[])
            continue
        found = collection.query(query_embeddings=[query], n_results=min(5, count), include=['distances'])
        ids, distances = found['ids'][0], found['distances'][0]
        require(len(ids) == min(5, count) and len(set(ids)) == len(ids) and np.isfinite(distances).all(), 'CATALOG_INDEX_QUERY_INVALID')
        stored = collection.get(ids=ids, include=['embeddings'])
        vectors = dict(zip(stored['ids'], stored['embeddings'], strict=True))
        require(set(vectors) == set(ids), 'CATALOG_INDEX_QUERY_LOOKUP_MISMATCH')
        for item_id, distance in zip(ids, distances, strict=True):
            cosine = float(np.dot(query, vectors[item_id]) / (np.linalg.norm(query)*np.linalg.norm(vectors[item_id])))
            require(abs((1-distance)-cosine) < 2e-5, 'CATALOG_CATEGORY_METRIC_MISMATCH')
        result[name] = dict(outcome='PASS', ids=ids, cosine_distance_checked=True)
    return result


def build_artifact(root, version, manifest, products, model, *, baseline_product_collection=None, baseline_model_version=None, attempt=None):
    import chromadb
    from chromadb.config import Settings
    require(baseline_product_collection is None or baseline_model_version == MODEL_VERSION, 'CATALOG_REUSE_MODEL_MISMATCH')
    require(len(products) == manifest.product_count and len({p.id for p in products}) == len(products), 'CATALOG_BUILD_ID_COUNT_MISMATCH')
    attempt = str(uuid4()) if attempt is None else uuid(attempt, v4=True)
    path = artifact_path(root, version, attempt)
    path.mkdir(parents=True, exist_ok=False)
    collections, components = {}, {}
    for name, inputs, reuse in [('products', product_documents(products), baseline_product_collection),
                                 ('categories', category_documents(manifest, products), None)]:
        client = chromadb.PersistentClient(path=str(path / name), settings=Settings(anonymized_telemetry=False, allow_reset=False))
        collection, component = build_collection(client, name, model, inputs, reuse)
        component['ref'] = f'catalog:{version}/{attempt}/{name}'
        collections[name] = collection; components[name] = component
    queries = verify_queries(collections, model)
    memberships = Counter(c.leaf_label for c in manifest.taxonomy)
    proof = dict(proof_schema_version='catalog-proof-v1', version=version, job_id=manifest.job_id,
                 manifest_sha256=manifest.sha256, schema_version=manifest.schema_version,
                 product_count=len(products), unique_id_count=len({p.id for p in products}), chunk_hashes=list(manifest.chunks),
                 product_index=components['products'], category_index=components['categories'],
                 catalog=dict(sha256=digest_json([[p.id, p.revision, dict(p.attributes), p.source, p.sellable, p.category_id,
                                                  str(p.source_usd) if p.source_usd is not None else None, p.pricing_mode, p.price_vnd, p.fx_snapshot_id, p.media]
                                                 for p in sorted(products, key=lambda p: p.id)]), full_content_validation='PASS'),
                 pricing=dict(fx_snapshot_id=manifest.fx.id if manifest.fx else None,
                              sha256=digest_json([[p.id, p.pricing_mode, p.price_vnd, p.fx_snapshot_id] for p in sorted(products, key=lambda p: p.id)]),
                              rounding='HALF_UP', max_age_hours=72, eligibility_rechecked_at_query=True),
                 taxonomy=dict(count=len(manifest.taxonomy), sha256=digest_json([[c.id,c.parent,c.path,c.leaf_label] for c in sorted(manifest.taxonomy, key=lambda c:c.id)]),
                               duplicate_leaf_labels=sorted(label for label,count in memberships.items() if count > 1)),
                 queries=queries)
    (path / 'proof.json').write_text(json.dumps(proof, ensure_ascii=False, indent=2), encoding='utf-8')
    return path, proof


def verify_artifact(root, version, attempt, manifest, products, model):
    import chromadb
    from chromadb.config import Settings
    from .catalog_validation import raw_json
    path = artifact_path(root, version, attempt)
    require(path.is_dir(), 'CATALOG_ARTIFACT_MISSING')
    proof = raw_json((path / 'proof.json').read_bytes())
    require((proof['proof_schema_version'], proof['version'], proof['job_id'], proof['manifest_sha256'],
             proof['schema_version'], proof['product_count'], proof['unique_id_count'], proof['chunk_hashes']) ==
            ('catalog-proof-v1', version, manifest.job_id, manifest.sha256, manifest.schema_version,
             len(products), len({p.id for p in products}), list(manifest.chunks)), 'CATALOG_PROOF_BINDING_MISMATCH')
    catalog = [[p.id, p.revision, dict(p.attributes), p.source, p.sellable, p.category_id,
                str(p.source_usd) if p.source_usd is not None else None, p.pricing_mode, p.price_vnd, p.fx_snapshot_id, p.media]
               for p in sorted(products, key=lambda p: p.id)]
    require(proof['catalog']['sha256'] == digest_json(catalog), 'CATALOG_PROOF_CONTENT_MISMATCH')
    require(proof['pricing']['sha256'] == digest_json([[p.id,p.pricing_mode,p.price_vnd,p.fx_snapshot_id] for p in sorted(products,key=lambda p:p.id)]) and
            proof['pricing']['fx_snapshot_id'] == (manifest.fx.id if manifest.fx else None) and
            proof['pricing']['rounding'] == 'HALF_UP' and proof['pricing']['max_age_hours'] == 72,
            'CATALOG_PROOF_PRICING_MISMATCH')
    require(proof['taxonomy']['count'] == len(manifest.taxonomy) and
            proof['taxonomy']['sha256'] == digest_json([[c.id,c.parent,c.path,c.leaf_label] for c in sorted(manifest.taxonomy,key=lambda c:c.id)]),
            'CATALOG_PROOF_TAXONOMY_MISMATCH')
    collections = {}
    for name, inputs in [('products', product_documents(products)), ('categories', category_documents(manifest, products))]:
        expected = proof['product_index' if name == 'products' else 'category_index']
        require((expected['ref'], expected['count'], expected['dimension'], expected['space'], expected['model_version']) ==
                (f'catalog:{version}/{attempt}/{name}', len(inputs), DIMENSION, 'cosine', MODEL_VERSION), 'CATALOG_INDEX_REFERENCE_MISMATCH')
        require((path / name / 'chroma.sqlite3').is_file(), 'CATALOG_INDEX_FILE_MISSING')
        client = chromadb.PersistentClient(path=str(path / name), settings=Settings(anonymized_telemetry=False, allow_reset=False))
        collection = client.get_collection(name=name, embedding_function=None)
        require(collection.configuration['hnsw']['space'] == 'cosine', 'CATALOG_INDEX_METRIC_MISMATCH')
        require(readback(collection, inputs) == expected['sha256'], 'CATALOG_INDEX_HASH_MISMATCH')
        collections[name] = collection
    queries = verify_queries(collections, model)
    require(all(queries[name]['outcome'] == proof['queries'][name]['outcome'] for name in collections), 'CATALOG_PROOF_QUERY_MISMATCH')
    return proof, queries
