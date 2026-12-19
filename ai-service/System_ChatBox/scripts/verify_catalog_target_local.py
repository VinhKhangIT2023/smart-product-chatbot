"""Fresh-process target proof/query verification; SQL reader and offline model."""
from datetime import datetime, timezone, timedelta
import hashlib
import json
import os
from pathlib import Path
import socket
import sys

from build_baseline_guarded import ROOT,PROJECT,MODEL_PATH,model_preflight,forbid_network
sys.path.insert(0,str(PROJECT))
from src.local_mysql import connect_local
from src.catalog_store import CatalogStore
from src.catalog_validation import require
from src.catalog_artifacts import verify_artifact
from src.catalog_query import GenerationQuery
from src.catalog_matching import GenerationMatching


def main():
    evidence = ROOT / 'docs/verification/evidence/2026-10-10-A04'
    out = evidence / 'target-restart01.json'
    require(not out.exists(),'EXISTING_RECEIPT_NO_OVERWRITE')
    prior = json.loads((evidence/'target-index02.json').read_text('utf-8'))
    require(prior['outcome']=='PASS','CATALOG_BUILD_NOT_VERIFIED')
    credentials = json.loads(sys.stdin.readline())
    require(set(credentials)=={'thesis_ai_test_reader'},'CATALOG_READER_ONLY_REQUIRED')
    store = CatalogStore(lambda:connect_local('thesis_ai_test_reader',credentials['thesis_ai_test_reader']))
    manifest,products = store.snapshot(prior['version'])
    require(model_preflight()==prior['model_files'],'CATALOG_MODEL_FILES_CHANGED')
    # Only model/Chroma initialization runs under blocked sockets. SQL queries
    # below use the verified reader/TLS after restoring original socket methods.
    os.environ.update(HF_HUB_OFFLINE='1',TRANSFORMERS_OFFLINE='1',HF_HUB_DISABLE_TELEMETRY='1',ANONYMIZED_TELEMETRY='False')
    originals = (socket.socket.connect,socket.socket.connect_ex,socket.create_connection,socket.getaddrinfo)
    socket.socket.connect=forbid_network;socket.socket.connect_ex=forbid_network
    socket.create_connection=forbid_network;socket.getaddrinfo=forbid_network
    import torch
    import chromadb
    from chromadb.config import Settings
    from sentence_transformers import SentenceTransformer
    from src.size_normalization import parse_size_request
    torch.set_num_threads(4)
    model = SentenceTransformer(str(MODEL_PATH),device='cpu',local_files_only=True,trust_remote_code=False,token=False,model_kwargs={'use_safetensors':True})
    proof,queries = verify_artifact(PROJECT/'runtime-artifacts/generations',prior['version'],prior['attempt'],manifest,products,model)
    stage=Path(prior['stage_path'])
    require(hashlib.sha256((stage/'proof.json').read_bytes()).hexdigest()==prior['proof_sha256'],'CATALOG_PROOF_FILE_CHANGED')
    collections = {name:chromadb.PersistentClient(path=str(stage/name),settings=Settings(anonymized_telemetry=False,allow_reset=False)).get_collection(name,embedding_function=None) for name in ('products','categories')}
    matching = GenerationMatching(prior['version'],manifest,products,model,collections['products'],collections['categories'],store.clock)
    resolved = matching.resolve_categories('cốc cà phê')
    require(bool(resolved) and set(resolved)<=matching.leaf_labels,'CATALOG_BOUND_CATEGORY_INVALID')
    socket.socket.connect,socket.socket.connect_ex,socket.create_connection,socket.getaddrinfo=originals
    query = GenerationQuery(store,prior['version'],manifest,matching.resolve_categories,parse_size=parse_size_request,size_tolerance=.20)
    candidates=query.filter(dict(category='cốc cà phê',price_range='0-500000'),set(),['USD_DERIVED','FIXED_VND'])
    ranked=matching.rank(candidates,dict(category='cốc cà phê',free_text='cốc uống cà phê'),['USD_DERIVED','FIXED_VND'])
    require(len(ranked)==5 and all(0<p['effective_price_vnd']<=500000 and '_similarity_score' in p for p in ranked),'CATALOG_BOUND_VND_RANK_INVALID')
    require(query.filter({},set(),['FIXED_VND'])==[],'CATALOG_FIXED_ONLY_ELIGIBILITY_INVALID')
    stats=query.price_stats('cốc cà phê',['USD_DERIVED','FIXED_VND'])
    require(stats is not None and stats['min_vnd']>0 and stats['max_vnd']>=stats['min_vnd'],'CATALOG_VND_STATS_INVALID')
    expired=CatalogStore(store.connect,clock=lambda:datetime.now(timezone.utc)+timedelta(days=4))
    expiry_query=GenerationQuery(expired,prior['version'],manifest,matching.resolve_categories,parse_size=parse_size_request,size_tolerance=.20)
    require(expiry_query.filter({},set(),['USD_DERIVED','FIXED_VND'])==[],'CATALOG_STALE_ELIGIBILITY_INVALID')
    receipt=dict(recorded_utc=datetime.now(timezone.utc).isoformat(),outcome='PASS',layer='Fresh process: real AI-test SQL/TLS + offline model/target indexes/query; no Qwen/activation',
                 version=prior['version'],attempt=prior['attempt'],proof_sha256=prior['proof_sha256'],
                 product_index_sha256=proof['product_index']['sha256'],category_index_sha256=proof['category_index']['sha256'],
                 counts=[len(products),len(manifest.taxonomy)],full_persisted_hash_readback='PASS',queries=queries,
                 mapped_category_count=len(resolved),vnd_budget_sql_and_rank_ids=[p['product_id'] for p in ranked],
                 vnd_stats={k:str(v) for k,v in stats.items()},fixed_only_empty='PASS',fx_expired_all_modes_empty='PASS',
                 limits='Structural functional checks, not relevance labels. Target test DB only, no READY transition/CAS/internal HTTP/web activation/A06 conversation or final science. No provider calls.')
    out.write_text(json.dumps(receipt,indent=2),encoding='utf-8');print(json.dumps(receipt))


if __name__=='__main__':
    try:main()
    except Exception as exc:
        print(json.dumps(dict(outcome='FAIL',error_type=type(exc).__name__,safe_code=str(exc) if type(exc).__name__=='CatalogInvalid' else None)))
        sys.exit(1)
