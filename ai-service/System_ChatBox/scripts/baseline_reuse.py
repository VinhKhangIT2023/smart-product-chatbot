"""Full readback of the delivered baseline before optional immutable reuse."""
import hashlib
import json
from pathlib import Path

from build_baseline_guarded import ROOT, PROJECT, product_inputs
from src.catalog_artifacts import MODEL_VERSION
from src.catalog_validation import require


def baseline_hash(connect):
    digest = hashlib.sha256()
    connection = connect()
    try:
        with connection.cursor() as cursor:
            cursor.execute('SELECT * FROM products ORDER BY product_id')
            rows = cursor.fetchall()
        for row in rows:
            digest.update(json.dumps(row,ensure_ascii=False,separators=(',', ':'),default=str).encode('utf-8'))
            digest.update(b'\n')
        return len(rows),digest.hexdigest()
    finally:connection.close()


def baseline_preflight(products):
    import numpy as np
    import chromadb
    from chromadb.config import Settings
    prior = json.loads((ROOT / 'docs/verification/evidence/2026-10-09-A02/baseline-index01.json').read_text('utf-8'))
    require(prior['result'] == 'PASS' and MODEL_VERSION.endswith('@' + prior['model_revision']), 'CATALOG_BASELINE_MODEL_MISMATCH')
    stage = Path(prior['stage_path']).resolve()
    require(stage.parent == (PROJECT / 'runtime-artifacts/baseline-staging').resolve() and not stage.is_symlink(), 'CATALOG_BASELINE_PATH_INVALID')
    require(json.loads((stage / 'manifest.json').read_text('utf-8')) == prior, 'CATALOG_BASELINE_RECEIPT_CHANGED')
    client = chromadb.PersistentClient(path=str(stage / 'products'), settings=Settings(anonymized_telemetry=False, allow_reset=False))
    collection = client.get_collection(name='products', embedding_function=None)
    rows = [(p.id,p.attributes['title'],p.attributes['embedding_text'],p.source_usd,p.attributes['leaf_category']) for p in sorted(products,key=lambda p:p.id)]
    ids,texts,metadata = product_inputs(rows)
    require(collection.count() == len(ids), 'CATALOG_BASELINE_REUSE_COUNT_MISMATCH')
    digest = hashlib.sha256()
    for start in range(0,len(ids),256):
        wanted = {i:(d,m) for i,d,m in zip(ids[start:start+256],texts[start:start+256],metadata[start:start+256],strict=True)}
        stored = collection.get(ids=list(wanted), include=['documents','metadatas','embeddings'])
        require(set(stored['ids']) == set(wanted) and len(stored['ids']) == len(wanted), 'CATALOG_BASELINE_REUSE_ID_MISMATCH')
        observed = {}
        for item_id,document,meta,vector in zip(stored['ids'],stored['documents'],stored['metadatas'],stored['embeddings'],strict=True):
            require((document,meta) == wanted[item_id], 'CATALOG_BASELINE_REUSE_TEXT_MISMATCH')
            observed[item_id] = np.asarray(vector,dtype='<f4')
        for item_id in wanted: digest.update(item_id.encode('utf-8') + b'\0' + observed[item_id].tobytes())
    expected = next(c for c in prior['collections'] if c['name'] == 'products')
    require(digest.hexdigest() == expected['vector_sequence_sha256'], 'CATALOG_BASELINE_REUSE_VECTOR_MISMATCH')
    return collection, digest.hexdigest()
