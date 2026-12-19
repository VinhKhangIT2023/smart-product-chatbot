"""Closed serial profile identity. Reading pins never imports model packages."""
import hashlib
import json
from pathlib import Path
from .bge import CONFIG, GRAPH_FILES, MAX_DOCUMENTS, RUNTIME_VERSION

AI = Path(__file__).resolve().parents[2]
ACTIVE_GENERATION = 'ff6606a1-720b-4007-bf53-772fd4dd7f10'
PREPARED_LABEL = 'serial420-base01'
RETAINED_PROOFS = (
    ('02023a06-c25b-4889-9e0f-f6074ade5f85','b6db12ce-1fff-4168-b763-e89771f2077f',
     'cf53d27677330f16cdac368d7fd0d80d4085a63fe26277ab920ac5f105a0e056'),
    ('132633b8-f4b4-43a3-9c22-88ebb4497117','8f6c5ed7-d6bb-4a71-8c1d-128e7f901073',
     '2b964c80560b00cbf10cd0904356a2b7fce82059fcfc94f3dd649f996ceba9f7'),
    ('08d78b81-9209-469e-a933-b91edf11fd13','98e15e3b-b675-426d-8d99-ca4d86e83143',
     '4745acdfca4622e06dab9b5fa8671c91be54ca9c5cebfbc80d9af6bf4e4f57d9'))
MODEL = 'BAAI/bge-reranker-v2-m3'
REVISION = '953dc6f6f85a1b2dbfca4c34a2796e7dde08d41e'
# Wire validator needs this closed constant without importing numpy. A fixture
# check compares it with the frozen AIU-03 verifier's actual CONFIG.
BASE_CONFIG=dict(profile_version='compact-v32-128',max_tokens=128,dimension=384,dtype='float32-le',normalized=True,
    model_version='sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2@e8f8c211226b894fcb81acc59f3b34ba3efd5f42',
    lexical='bm25',k1='1.2',b='0.75',rrf_k=60,fusion_window=100,ranking_mode='hybrid_rrf',reranker='OFF_D3a_A')
CONFIGURATION = dict(CONFIG, backend='onnxruntime', runtime_version=RUNTIME_VERSION,
    graph_files_sha256={name: row['sha256'] for name, row in GRAPH_FILES.items()},
    inter_op_threads=1, execution_mode='SEQUENTIAL', optimization='ALL', candidates=MAX_DOCUMENTS,
    audit_top_k=12, card_top_k=5, profile='compact_profile', ranking_mode='hybrid_bge',
    tie_break='product_id', lifecycle='serial-process-v1',entry_available_bytes=3*1024**3,
    pre_weights_available_bytes=3*1024**3,host_floor_bytes=1024**3,host_floor_seconds=1,process_commit_limit_bytes=3*1024**3)


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False).encode()


def sources():
    names = ('integration/aiu06/serial_identity.py', 'integration/aiu06/serial_runtime.py',
        'integration/aiu06/serial_product.py', 'integration/aiu06/serial_product_window.py',
        'integration/aiu06/serial_live.py','integration/aiu06/authorization.py','integration/aiu06/live_engine.py',
        'scripts/aiu06_serial_phase.py', 'integration/aiu06/bge.py', 'integration/aiu06/bge_tokenizer.py', 'integration/aiu06/retrieval.py',
        'integration/aiu06/bge-model-files.json', 'integration/aiu06/bge-onnx-files.json',
        'integration/aiu04/engine.py', 'integration/aiu04/dialogue.py', 'integration/aiu04/retained_artifacts.py',
        'integration/aiu04/dialogue-parent.json', 'integration/aiu04/context.py','integration/aiu04/http.py','integration/aiu04/protocol.py',
        'scripts/aiu06_serial_serve.py','scripts/aiu06_serial_service.ps1',
        'integration/aiu07/__init__.py','integration/aiu07/session_policy.py',
        'integration/aiu07/deployment.py','integration/aiu07/authorization.py',
        'integration/aiu07/runtime_evidence.py','integration/aiu07/callback_evidence.py','integration/aiu07/task_memory.py','integration/aiu07/model_window.py',
        'integration/aiu07/context_profile.py','integration/aiu07/runtime_guard.py',
        'integration/aiu07/maintenance_window.py','integration/aiu07/fresh_phase.py',
        'integration/aiu07/maintenance.py',
        'integration/aiu07/maintenance_service.py','integration/aiu07/controller_snapshot.py','scripts/aiu07_maintenance_serve.py',
        'integration/aiu07/legacy_rollback.py','scripts/aiu07_legacy_serve.py',
        'scripts/aiu07_session_serve.py',
        'integration/aiu06/conservative_accounting_reader.py','integration/aiu06/conservative_dialogue.py',
        'integration/aiu06/provider_rejections.py',
        'integration/aiu06/conservative_pillow.py','System_ChatBox/src/conservative_pillow.py',
        'integration/continuous_demo/conservative-pillow-20261121.json',
        'integration/aiu06/conservative_trial.py','System_ChatBox/src/conservative_trial.py',
        'integration/continuous_demo/conservative-trial-timeout-20261121.json',
        'integration/continuous_demo/recovered-http429-20261121.json',
        'System_ChatBox/src/standing_budget.py','System_ChatBox/src/conservative_accounting.py',
        'System_ChatBox/src/conservative_dialogue.py','System_ChatBox/src/provider_rejections.py','integration/continuous_demo/conservative-20261120.json',
        'integration/continuous_demo/authorization.py','integration/continuous_demo/budget.py',
        'integration/continuous_demo/models.py','integration/continuous_demo/artifacts.py',
        'integration/continuous_demo/reprice.py','integration/continuous_demo/recovery.py',
        'integration/continuous_demo/publication.py','integration/continuous_demo/runtime.py',
        'integration/continuous_demo/http.py','scripts/continuous_demo_serve.py')
    return {name: sha(AI / name) for name in names}


def identity():
    files = json.loads((AI / 'integration/aiu06/bge-model-files.json').read_bytes())
    return dict(model=MODEL, revision=REVISION, config=CONFIGURATION, code_sha256=sources(),
        model_files_sha256=hashlib.sha256(canonical(files)).hexdigest())
