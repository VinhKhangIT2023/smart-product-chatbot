"""A04 real frozen snapshot in AI test DB + fresh offline target artifact.

Uses approved local credentials on stdin. Never activates, changes baseline
products/indexes, contacts Qwen, or writes to a web database.
"""
from datetime import datetime, timezone
import hashlib
import argparse
import json
import os
from pathlib import Path
import shutil
import socket
import sys
import time

from build_baseline_guarded import ROOT, PROJECT, MODEL_PATH, model_preflight, forbid_network, product_inputs

sys.path.insert(0, str(PROJECT))
from src.catalog_store import CatalogStore
from src.catalog_validation import require
from src.local_mysql import connect_local
from src.catalog_artifacts import MODEL_VERSION, build_artifact
from test_catalog_store_local import baseline_hash

VERSION = '03122b48-d778-4b52-bb51-e8b724cd0dc7'
EVIDENCE = ROOT / 'docs/verification/evidence/2026-10-10-A04'
ARGS = argparse.ArgumentParser()
ARGS.add_argument('--attempt',type=int,choices=(1,2),default=1)
OPTIONS = ARGS.parse_args()


from baseline_reuse import baseline_preflight


def main():
    receipt_path = EVIDENCE / f'target-index{OPTIONS.attempt:02}.json'
    require(not receipt_path.exists(), 'EXISTING_RECEIPT_NO_OVERWRITE')
    started = time.monotonic()
    secret = json.loads(sys.stdin.readline())
    require(set(secret) == {'thesis_ai_test_writer','thesis_ai_test_reader'}, 'CATALOG_TEST_ACCOUNTS_ONLY')
    writer = CatalogStore(lambda: connect_local('thesis_ai_test_writer', secret['thesis_ai_test_writer']))
    reader = CatalogStore(lambda: connect_local('thesis_ai_test_reader', secret['thesis_ai_test_reader']))
    require(not writer.initialize_schema(), 'CATALOG_TEST_SCHEMA_MUST_ALREADY_BE_VERIFIED')
    before = baseline_hash(reader.connect)
    source = PROJECT / 'runtime-artifacts/generation-inputs' / VERSION
    body = (source / 'manifest.json').read_bytes()
    writer.receive_manifest(VERSION, body)
    for number,path in enumerate(sorted(source.glob('chunk-*.json'))):
        writer.receive_chunk(VERSION,number,path.read_bytes())
        print(json.dumps(dict(phase='TEST_SQL_CHUNK',number=number)),flush=True)
    manifest,products = reader.snapshot(VERSION)
    after = baseline_hash(reader.connect)
    require(before == after, 'CATALOG_BASELINE_SQL_CHANGED')
    secret.clear()
    files = model_preflight()
    free = shutil.disk_usage(PROJECT).free
    require(free >= 5*1024**3, 'CATALOG_BUILD_DISK_LOW')
    os.environ.update(HF_HUB_OFFLINE='1',TRANSFORMERS_OFFLINE='1',HF_HUB_DISABLE_TELEMETRY='1',ANONYMIZED_TELEMETRY='False')
    socket.socket.connect = forbid_network; socket.socket.connect_ex = forbid_network
    socket.create_connection = forbid_network; socket.getaddrinfo = forbid_network
    import torch
    from sentence_transformers import SentenceTransformer
    torch.set_num_threads(4)
    model = SentenceTransformer(str(MODEL_PATH),device='cpu',local_files_only=True,trust_remote_code=False,
                                token=False,model_kwargs={'use_safetensors':True})
    require(model.max_seq_length == 128 and model.get_sentence_embedding_dimension() == 384, 'CATALOG_MODEL_REGIMEN_CHANGED')
    reuse,base_vector_hash = baseline_preflight(products)
    print(json.dumps(dict(phase='FRESH_TARGET_INDEX_BUILD',products=len(products),taxonomy=len(manifest.taxonomy))),flush=True)
    stage,proof = build_artifact(PROJECT / 'runtime-artifacts/generations',VERSION,manifest,products,model,
                                 baseline_product_collection=reuse,baseline_model_version=MODEL_VERSION)
    receipt = dict(recorded_utc=datetime.now(timezone.utc).isoformat(),outcome='PASS',version=VERSION,
                   layer='REAL AI-test SQL snapshot/Decimal + offline MiniLM/Chroma immutable generation; no activation',
                   stage_path=str(stage),attempt=stage.name,proof_sha256=hashlib.sha256((stage/'proof.json').read_bytes()).hexdigest(),
                   model_files=files,model_files_sha256=hashlib.sha256(json.dumps(files,sort_keys=True,separators=(',',':')).encode()).hexdigest(),
                   product_index=proof['product_index'],category_index=proof['category_index'],
                   taxonomy_duplicate_leaf_labels=len(proof['taxonomy']['duplicate_leaf_labels']),
                   baseline_sql_before_after=before==after,baseline_sql_full39_hash=before[1],baseline_vector_sequence_sha256=base_vector_hash,
                   disk_free_before=free,duration_seconds=time.monotonic()-started,
                   limits='Build/full readback/sample cosine query only. Fresh-process artifact proof, VND rule/stats/near integration, READY lifecycle/CAS/HTTP/web publication/A06 still pending. No Qwen, baseline index mutation or relevance labels.')
    receipt_path.write_text(json.dumps(receipt,indent=2),encoding='utf-8')
    print(json.dumps(receipt),flush=True)


if __name__ == '__main__':
    try: main()
    except Exception as exc:
        receipt = dict(recorded_utc=datetime.now(timezone.utc).isoformat(),outcome='FAIL',error_type=type(exc).__name__,
                       safe_code=str(exc) if type(exc).__name__ in ('CatalogInvalid','CatalogConflict') else None,
                       limits='Native exception suppressed; partial SQL/artifacts retained. Inspect before retry, never delete/replace.')
        path = EVIDENCE / f'target-index{OPTIONS.attempt:02}.json'
        if not path.exists(): path.write_text(json.dumps(receipt,indent=2),encoding='utf-8')
        print(json.dumps(receipt),flush=True); sys.exit(1)
