"""Fresh-process persistence/query check of the completed baseline staging."""
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import socket
import sys

from build_baseline_guarded import ROOT, PROJECT, EVIDENCE, MODEL_PATH, model_preflight, product_inputs, require, forbid_network


def main():
    evidence = EVIDENCE / 'baseline-index-restart01.json'
    require(not evidence.exists(), 'NO_RECEIPT_OVERWRITE')
    manifest = json.loads((EVIDENCE / 'baseline-index01.json').read_text('utf-8'))
    require(manifest['result'] == 'PASS', 'INDEX_NOT_READY')
    stage = Path(manifest['stage_path']).resolve()
    require(stage.parent == (PROJECT / 'runtime-artifacts/baseline-staging').resolve(), 'STAGING_PATH_OUTSIDE_ROOT')
    require(json.loads((stage / 'manifest.json').read_text('utf-8')) == manifest, 'MANIFEST_CHANGED')
    require(model_preflight() == manifest['model_files'], 'MODEL_FILES_CHANGED')
    sys.path.insert(0, str(PROJECT))
    from import_catalog_guarded import read_catalog, HEADER
    source = read_catalog()
    positions = [HEADER.index(n) for n in ('product_id', 'title', 'embedding_text', 'price', 'leaf_category')]
    rows = sorted(tuple(row[i] for i in positions) for row in source)
    ids, texts, metadata = product_inputs(rows)
    categories = sorted({r[4].strip() for r in rows if r[4] and r[4].strip()})
    os.environ.update(HF_HUB_OFFLINE='1', TRANSFORMERS_OFFLINE='1', HF_HUB_DISABLE_TELEMETRY='1', ANONYMIZED_TELEMETRY='False',
                      EMBEDDING_MODEL_NAME=str(MODEL_PATH), CHROMA_DB_PATH=str(stage / 'products'), CATEGORY_DB_PATH=str(stage / 'categories'))
    socket.socket.connect = forbid_network
    socket.socket.connect_ex = forbid_network
    socket.create_connection = forbid_network
    socket.getaddrinfo = forbid_network
    import dotenv
    dotenv.load_dotenv = lambda *args, **kwargs: False  # Never read an unrelated .env.
    import numpy as np
    import torch
    import chromadb
    from chromadb.config import Settings
    from src import vector_search, category_mapper
    torch.set_num_threads(4)
    persistent = chromadb.PersistentClient
    chromadb.PersistentClient = lambda **kwargs: persistent(**dict(kwargs, settings=Settings(anonymized_telemetry=False, allow_reset=False)))
    results = []
    for child, name, wanted_ids, wanted_texts, wanted_metadata in (
            ('products', 'products', ids, texts, metadata), ('categories', 'leaf_categories', categories, categories, [{'leaf_category': c} for c in categories])):
        collection = chromadb.PersistentClient(path=str(stage / child)).get_collection(name=name, embedding_function=None)
        require(collection.count() == len(wanted_ids), 'PERSISTED_COUNT_CHANGED')
        digest = hashlib.sha256()
        for start in range(0, len(wanted_ids), 256):
            expected = {i: (t, m) for i, t, m in zip(wanted_ids[start:start + 256], wanted_texts[start:start + 256], wanted_metadata[start:start + 256])}
            stored = collection.get(ids=list(expected), include=['documents', 'metadatas', 'embeddings'])
            require(set(stored['ids']) == set(expected) and len(stored['ids']) == len(expected), 'PERSISTED_ID_COVERAGE')
            observed = {}
            for product_id, document, meta, vector in zip(stored['ids'], stored['documents'], stored['metadatas'], stored['embeddings']):
                require((document, meta) == expected[product_id], 'PERSISTED_CONTENT_CHANGED')
                observed[product_id] = np.asarray(vector, dtype='<f4')
            for product_id in expected:
                digest.update(product_id.encode('utf-8') + b'\0' + observed[product_id].tobytes())
        prior = next(c for c in manifest['collections'] if c['name'] == name)
        require(digest.hexdigest() == prior['vector_sequence_sha256'], 'PERSISTED_VECTOR_SEQUENCE_CHANGED')
        results.append({'collection': name, 'count': len(wanted_ids), 'all_ids_text_metadata_vectors': 'PASS'})
    slots = {'category': 'cốc cà phê', 'free_text': 'cốc uống cà phê'}
    candidates = [{'product_id': r[0], 'title': r[1], 'price': float(r[3]), 'leaf_category': r[4]} for r in rows[:30]]
    ranked = vector_search.semantic_rank(candidates, slots)
    require(vector_search._model is not None and vector_search._collection is not None and len(ranked) == 5 and
            all(np.isfinite(p['_similarity_score']) for p in ranked), 'ACTUAL_SEMANTIC_RANK_FALLBACK')
    query = vector_search._model.encode(vector_search.build_query_text(slots), normalize_embeddings=True)
    vectors = vector_search._collection.get(ids=[p['product_id'] for p in candidates], include=['embeddings'])
    by_id = dict(zip(vectors['ids'], vectors['embeddings']))
    expected_rank = sorted(candidates, key=lambda p: round(float(np.dot(query, by_id[p['product_id']]) / (np.linalg.norm(query) * np.linalg.norm(by_id[p['product_id']]))), 4), reverse=True)[:5]
    require([p['product_id'] for p in ranked] == [p['product_id'] for p in expected_rank], 'SOURCE_COSINE_RANK_DIFFERS')
    resolved = category_mapper.resolve_leaf_categories('cốc cà phê')
    require(category_mapper._model is not None and category_mapper._collection is not None, 'ACTUAL_CATEGORY_INDEX_FALLBACK')
    result = {'recorded_utc': datetime.now(timezone.utc).isoformat(), 'result': 'PASS', 'stage_path': str(stage),
              'full_persistence': results, 'source_semantic_rank': 'PASS_REAL_MODEL_INDEX_INDEPENDENT_COSINE',
              'source_rank_ids': [p['product_id'] for p in ranked], 'category_index_initialized': True,
              'resolved_category_count': len(resolved), 'resolved_hints_absent_from_sql': sorted(set(resolved) - set(categories)),
              'limits': 'Fresh process, sockets blocked, no build/encode of catalog or provider calls. Source ranking/category query real; no relevance score, target taxonomy/FX proof or Qwen HTTP. Category builder L2 retained; source uses1-distance as if cosine, so thresholds are not a calibrated cosine similarity.'}
    evidence.write_text(json.dumps(result, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
    print(json.dumps(result, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        print(json.dumps({'result': 'FAIL', 'error_type': type(error).__name__, 'limits': 'No native error/secret; retained artifacts.'}), flush=True)
        sys.exit(1)
