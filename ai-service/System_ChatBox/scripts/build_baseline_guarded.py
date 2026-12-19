"""Build fresh, offline baseline indexes from the verified read-only AI DB.

No active pointer, old collection, source CSV or SQL row is modified. Failed
staging is retained. This is the delivered USD baseline, not an A04 READY proof.
"""
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import sys
import time
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[2]
PROJECT = ROOT / 'System_ChatBox'
EVIDENCE = ROOT / 'docs/verification/evidence/2026-10-09-A02'
REVISION = 'e8f8c211226b894fcb81acc59f3b34ba3efd5f42'
MODEL_PATH = PROJECT / 'runtime-artifacts/models' / (REVISION + '-attempt03')
FILES = ('1_Pooling/config.json', 'config.json', 'config_sentence_transformers.json',
         'model.safetensors', 'modules.json', 'sentence_bert_config.json',
         'sentencepiece.bpe.model', 'special_tokens_map.json', 'tokenizer.json', 'tokenizer_config.json')
BATCH_SIZE = 32


def require(condition, code):
    if not condition:
        raise ValueError(code)


def sha256_file(path):
    digest = hashlib.sha256()
    with path.open('rb') as file:
        for block in iter(lambda: file.read(4 * 1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def model_preflight():
    receipt = json.loads((EVIDENCE / 'embedding-download03.json').read_text('utf-8'))
    require(receipt['result'] == 'PASS' and receipt['revision'] == REVISION and
            Path(receipt['model_local_path']).resolve() == MODEL_PATH.resolve(), 'MODEL_RECEIPT_MISMATCH')
    metadata = json.loads((EVIDENCE / 'embedding-metadata01.json').read_text('utf-8'))
    require(metadata['revision'] == REVISION, 'MODEL_REVISION_CHANGED')
    upstream = {f['name']: f for f in metadata['files']}
    result = []
    for name in FILES:
        path = MODEL_PATH / name
        require(path.is_file() and not path.is_symlink() and path.stat().st_size == upstream[name]['size'], 'MODEL_FILE_INVALID')
        digest = sha256_file(path)
        if upstream[name]['lfs']:
            require(digest == upstream[name]['lfs']['sha256'], 'MODEL_LFS_HASH_CHANGED')
        result.append({'name': name, 'bytes': path.stat().st_size, 'sha256': digest})
    modules = json.loads((MODEL_PATH / 'modules.json').read_text('utf-8'))
    require([m['type'] for m in modules] == ['sentence_transformers.models.Transformer', 'sentence_transformers.models.Pooling'], 'MODEL_MODULE_CHANGED')
    return result


def product_inputs(rows):
    # Exactly the fields/truncation/fallback of the delivered product builder.
    ids, texts, metadata = [], [], []
    for product_id, title, embedding_text, price, category in rows:
        text = embedding_text or title or ''
        require(bool(text.strip()), 'EMPTY_PRODUCT_EMBEDDING_TEXT')
        ids.append(str(product_id))
        texts.append(text)
        metadata.append({'title': (title or '')[:500], 'price': float(price) if price is not None else 0.0,
                         'leaf_category': (category or '')[:200]})
    require(len(ids) == len(set(ids)), 'DUPLICATE_PRODUCT_ID')
    return ids, texts, metadata


def checked_vectors(model, texts):
    import numpy as np
    vectors = np.asarray(model.encode(texts, batch_size=BATCH_SIZE, normalize_embeddings=True,
                                      show_progress_bar=False), dtype=np.float32)
    require(vectors.shape == (len(texts), 384) and np.isfinite(vectors).all(), 'VECTOR_SHAPE_OR_FINITE')
    require(np.allclose(np.linalg.norm(vectors, axis=1), 1, atol=1e-5), 'VECTOR_NOT_NORMALIZED')
    return vectors


def build_collection(client, name, model, ids, texts, metadata):
    import numpy as np
    collection = client.create_collection(name=name, embedding_function=None,
                                          configuration={'hnsw': {'space': 'l2', 'num_threads': 4}})
    # L2 is the delivered builders' default. Do not silently change thresholds.
    vector_digest = hashlib.sha256()
    expected = {}
    for start in range(0, len(ids), BATCH_SIZE):
        end = start + BATCH_SIZE
        vectors = checked_vectors(model, texts[start:end])
        for product_id, vector in zip(ids[start:end], vectors):
            raw = vector.astype('<f4').tobytes()
            vector_digest.update(product_id.encode('utf-8') + b'\0' + raw)
            expected[product_id] = hashlib.sha256(raw).hexdigest()
        collection.add(ids=ids[start:end], documents=texts[start:end], metadatas=metadata[start:end], embeddings=vectors.tolist())
        if start == 0 or end // 256 != start // 256 or end >= len(ids):
            print(json.dumps({'phase': 'ENCODE_ADD', 'collection': name, 'done': min(end, len(ids)), 'total': len(ids)}), flush=True)
    require(collection.count() == len(ids), 'INDEX_COUNT_MISMATCH')
    seen = set()
    for start in range(0, len(ids), 256):
        wanted = {i: (d, m) for i, d, m in zip(ids[start:start + 256], texts[start:start + 256], metadata[start:start + 256])}
        stored = collection.get(ids=list(wanted), include=['documents', 'metadatas', 'embeddings'])
        require(set(stored['ids']) == set(wanted) and len(stored['ids']) == len(wanted), 'INDEX_ID_COVERAGE')
        for product_id, document, meta, vector in zip(stored['ids'], stored['documents'], stored['metadatas'], stored['embeddings']):
            require((document, meta) == wanted[product_id], 'INDEX_DOCUMENT_OR_METADATA_CHANGED')
            raw = np.asarray(vector, dtype='<f4').tobytes()
            require(hashlib.sha256(raw).hexdigest() == expected[product_id], 'INDEX_VECTOR_READBACK_CHANGED')
            seen.add(product_id)
    require(seen == set(ids), 'INDEX_FULL_ID_COVERAGE')
    query = checked_vectors(model, ['cốc uống cà phê'])[0].tolist()
    found = collection.query(query_embeddings=[query], n_results=5, include=['distances'])
    require(len(found['ids'][0]) == 5 and set(found['ids'][0]) <= seen and
            np.isfinite(found['distances'][0]).all(), 'INDEX_QUERY_INVALID')
    return {'name': name, 'count': len(ids), 'dimension': 384, 'space': 'l2',
            'full_id_document_metadata_vector_readback': 'PASS', 'vector_sequence_sha256': vector_digest.hexdigest(),
            'synthetic_query_ids': found['ids'][0], 'query_finite_distances': 'PASS'}


def forbid_network(*args, **kwargs):
    raise RuntimeError('NETWORK_FORBIDDEN_DURING_LOCAL_MODEL_INDEX')


def main():
    started = time.monotonic()
    receipt_path = EVIDENCE / 'baseline-index01.json'
    require(not receipt_path.exists(), 'NO_RECEIPT_OVERWRITE')
    stage = None
    try:
        model_files = model_preflight()
        disk_free = shutil.disk_usage(PROJECT).free
        require(disk_free >= 5 * 1024**3, 'INSUFFICIENT_BUILD_DISK')
        sys.path.insert(0, str(PROJECT))
        from import_catalog_guarded import CSV_SHA, HEADER, read_catalog
        from src.local_mysql import connect_local
        source = read_catalog()
        positions = [HEADER.index(n) for n in ('product_id', 'title', 'embedding_text', 'price', 'leaf_category')]
        expected = sorted(tuple(row[i] for i in positions) for row in source)
        credentials = json.load(sys.stdin)
        require(set(credentials) == {'thesis_ai_reader'}, 'READER_ONLY_REQUIRED')
        connection = connect_local('thesis_ai_reader', credentials['thesis_ai_reader'])
        credentials.clear()
        try:
            with connection.cursor() as cursor:
                cursor.execute('SELECT product_id,title,embedding_text,price,leaf_category FROM products ORDER BY product_id')
                rows = list(cursor.fetchall())
                require(sorted(rows) == expected, 'SOURCE_SQL_BASELINE_MISMATCH')
        finally:
            connection.close()
        ids, texts, metadata = product_inputs(rows)
        categories = sorted({r[4].strip() for r in rows if r[4] and r[4].strip()})
        require(len(categories) >= 5, 'CATEGORY_COVERAGE_EMPTY')
        stage = PROJECT / 'runtime-artifacts/baseline-staging' / str(uuid4())
        stage.mkdir(parents=True, exist_ok=False)
        os.environ.update(HF_HUB_OFFLINE='1', TRANSFORMERS_OFFLINE='1', HF_HUB_DISABLE_TELEMETRY='1', ANONYMIZED_TELEMETRY='False')
        socket.socket.connect = forbid_network
        socket.socket.connect_ex = forbid_network
        socket.create_connection = forbid_network
        socket.getaddrinfo = forbid_network
        import torch
        from sentence_transformers import SentenceTransformer
        import chromadb
        from chromadb.config import Settings
        torch.set_num_threads(4)
        model = SentenceTransformer(str(MODEL_PATH), device='cpu', local_files_only=True,
                                    trust_remote_code=False, token=False, model_kwargs={'use_safetensors': True})
        clients = [chromadb.PersistentClient(path=str(stage / child), settings=Settings(anonymized_telemetry=False, allow_reset=False)) for child in ('products', 'categories')]
        results = [build_collection(clients[0], 'products', model, ids, texts, metadata),
                   build_collection(clients[1], 'leaf_categories', model, categories, categories, [{'leaf_category': c} for c in categories])]
        manifest = {'recorded_utc': datetime.now(timezone.utc).isoformat(), 'result': 'PASS', 'stage_path': str(stage),
                    'dataset_sha256': CSV_SHA, 'source_database': 'thesis_ai', 'account': 'thesis_ai_reader',
                    'model_revision': REVISION, 'model_path': str(MODEL_PATH), 'model_files': model_files,
                    'python': sys.version.split()[0], 'chroma_version': chromadb.__version__, 'torch_threads': 4,
                    'encode_batch_size': BATCH_SIZE, 'model_max_seq_length': model.max_seq_length,
                    'disk_free_before': disk_free, 'duration_seconds': time.monotonic() - started, 'collections': results,
                    'limits': 'Offline model/Chroma baseline USD; SQL reader only; fresh staging; full stored ID/text/metadata/vector readback. Query is structural, not relevance labels. No Qwen, active pointer, target VND/taxonomy proof, HTTP chat, web or final science.'}
        (stage / 'manifest.json').write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
        receipt_path.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
        print(json.dumps({'result': 'PASS', 'stage_path': str(stage), 'counts': [r['count'] for r in results]}), flush=True)
    except Exception as error:
        failure = {'recorded_utc': datetime.now(timezone.utc).isoformat(), 'result': 'FAIL', 'error_type': type(error).__name__,
                   'stage_path': str(stage) if stage else None, 'limits': 'Native error suppressed; partial staging retained; no blind retry.'}
        if not receipt_path.exists():
            receipt_path.write_text(json.dumps(failure, indent=2) + '\n', encoding='utf-8')
        print(json.dumps(failure), flush=True)
        raise SystemExit(1) from None


if __name__ == '__main__':
    main()
