"""Five-turn functional baseline smoke; not H02 pilot, labels or final science.

The actual delivered FastAPI /chat, slots, SQL rules and ranking are used.
Harness injections supply pinned TLS/reader/index and the approved shared Qwen
adapter without editing algorithm source, loading .env or enabling normal web.
"""
from contextlib import redirect_stdout, redirect_stderr
from copy import deepcopy
from datetime import datetime, timezone
import hashlib
import io
import json
import os
from pathlib import Path
import socket
import sys
from threading import Thread
import time

ROOT = Path(__file__).resolve().parents[2]
PROJECT = ROOT / 'System_ChatBox'
EVIDENCE = ROOT / 'docs/verification/evidence/2026-10-09-A02'
MESSAGES = [
    'Tôi muốn tìm một cốc uống cà phê.',
    'Ngân sách tối đa500.000đồng; giá không được vượt mức này.',
    'Tôi ưu tiên thương hiệu Ken Store, nhưng thương hiệu khác vẫn được nếu phù hợp.',
    'Tôi thích màu đen; đây là sở thích, không bắt buộc.',
    'Hãy gợi ý cốc theo nhu cầu vừa nêu: tối đa500.000đồng, ưu tiên Ken Store và màu đen.',
]


def require(condition, code):
    if not condition: raise ValueError(code)


def main():
    evidence = EVIDENCE / 'baseline-http01.json'
    require(not evidence.exists(), 'NO_RECEIPT_OVERWRITE')
    receipt = {'recorded_utc': datetime.now(timezone.utc).isoformat(), 'case_id': 'BASELINE-SMOKE-001',
               'result': 'RUNNING', 'turns': [], 'scope': 'Functional synthetic five-turn baseline, not H02 scoring/pilot/final. USD/26k estimate retained.'}
    client = engine = server = worker = listener = None
    progress = sys.stdout
    try:
        persisted = json.loads((EVIDENCE / 'baseline-index-restart01.json').read_text('utf-8'))
        require(persisted['result'] == 'PASS', 'INDEX_RESTART_NOT_VERIFIED')
        manifest = json.loads((EVIDENCE / 'baseline-index01.json').read_text('utf-8'))
        stage = Path(manifest['stage_path']).resolve()
        require(stage == Path(persisted['stage_path']).resolve() and stage.parent == (PROJECT / 'runtime-artifacts/baseline-staging').resolve(), 'INDEX_STAGE_CHANGED')
        credential = json.load(sys.stdin)
        require(set(credential) == {'key', 'reader_password'}, 'CREDENTIAL_INPUT_SHAPE')
        os.environ.update(HF_HUB_OFFLINE='1', TRANSFORMERS_OFFLINE='1', HF_HUB_DISABLE_TELEMETRY='1', ANONYMIZED_TELEMETRY='False',
                          EMBEDDING_MODEL_NAME=manifest['model_path'], CHROMA_DB_PATH=str(stage / 'products'), CATEGORY_DB_PATH=str(stage / 'categories'),
                          QWEN_MODEL='qwen/qwen3.8-27b', QWEN_API_KEY='', DB_USER='thesis_ai_reader', DB_PASSWORD='', DB_NAME='thesis_ai')
        sys.path.insert(0, str(PROJECT))
        import dotenv
        dotenv.load_dotenv = lambda *args, **kwargs: False
        import httpx
        import torch
        import chromadb
        from chromadb.config import Settings
        import uvicorn
        from sqlalchemy import create_engine, event
        from src.local_mysql import connect_local
        from src.development_qwen import DevelopmentQwen
        from src import need_extractor, vector_search
        import main as baseline
        torch.set_num_threads(4)
        client = DevelopmentQwen(credential.pop('key'), PROJECT / 'runtime-artifacts/development/qwen-budget.sqlite')
        preflight = client.preflight()
        require(preflight['batch']['unresolved'] == 0, 'PRIOR_PROVIDER_OUTCOME_UNRESOLVED')
        receipt['budget_before'] = preflight['batch']
        password = credential.pop('reader_password')
        engine = create_engine('mysql+pymysql://', creator=lambda: connect_local('thesis_ai_reader', password), pool_pre_ping=True)
        selects = []
        @event.listens_for(engine, 'before_cursor_execute')
        def readonly_statement(connection, cursor, statement, parameters, context, many):
            require(statement.lstrip().upper().startswith('SELECT'), 'ONLY_SQL_SELECT_ALLOWED')
            selects.append(hashlib.sha256(statement.encode('utf-8')).hexdigest())
        baseline.create_engine = lambda *args, **kwargs: engine
        baseline.qwen_client = client
        need_extractor._client = client
        persistent = chromadb.PersistentClient
        chromadb.PersistentClient = lambda **kwargs: persistent(**dict(kwargs, settings=Settings(anonymized_telemetry=False, allow_reset=False)))
        extraction = []
        actual_extract = baseline.extract_slots
        def capture_extraction(*args, **kwargs):
            result = actual_extract(*args, **kwargs)
            extraction.append(deepcopy(result))
            return result
        baseline.extract_slots = capture_extraction
        listener = socket.socket()
        listener.bind(('127.0.0.1', 0))
        listener.listen(128)
        port = listener.getsockname()[1]
        server = uvicorn.Server(uvicorn.Config(baseline.app, host='127.0.0.1', port=port, workers=1,
                                               access_log=False, log_config=None, log_level='critical'))
        # Source error/JSON diagnostics are discarded, never written to evidence.
        with redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()):
            worker = Thread(target=server.run, kwargs={'sockets': [listener]}, daemon=True)
            worker.start()
            deadline = time.monotonic() + 15
            while not server.started and worker.is_alive() and time.monotonic() < deadline:
                time.sleep(.05)
            require(server.started, 'LOCAL_BASELINE_SERVER_NOT_STARTED')
            with httpx.Client(base_url=f'http://127.0.0.1:{port}', trust_env=False, timeout=210) as http:
                before = client.budget.summary()['claims']
                blank = http.post('/chat', json={'message': ' '})
                require(blank.status_code == 400 and client.budget.summary()['claims'] == before, 'BLANK_INPUT_GUARD_FAILED')
                receipt['blank_http400_no_provider_claim'] = 'PASS'
                session_id = None
                for turn, message in enumerate(MESSAGES, 1):
                    started = time.monotonic()
                    response = http.post('/chat', json={'session_id': session_id, 'message': message})
                    require(response.status_code == 200, 'BASELINE_CHAT_HTTP_FAILED')
                    body = response.json()
                    require(set(body) == {'session_id', 'reply', 'action', 'slots', 'recommended_products'}, 'BASELINE_RESPONSE_SCHEMA_CHANGED')
                    current_id = body['session_id']
                    require(session_id is None or current_id == session_id, 'BASELINE_CONTEXT_CHANGED')
                    session_id = current_id
                    reply = body['reply']
                    products = body['recommended_products']
                    state = baseline.session_manager.get_or_create(session_id)
                    entry = {'turn': turn, 'http_status': 200, 'action': body['action'], 'slots': body['slots'],
                             'extracted_fields': extraction[-1], 'hard_constraint_slots': sorted(state.hard_constraint_slots),
                             'product_ids': [p['product_id'] for p in products], 'match_types': [p.get('match_type') for p in products],
                             'reply_nonempty': bool(reply.strip()), 'reply_sha256': hashlib.sha256(reply.encode('utf-8')).hexdigest(),
                             'elapsed_server_roundtrip_seconds': time.monotonic() - started,
                             'provider_claims_after': client.budget.summary()['claims'], 'sql_selects_after': len(selects)}
                    receipt['turns'].append(entry)
                    require(client.budget.summary()['unresolved'] == 0 and not reply.startswith('[Lỗi gọi Qwen API:') and bool(reply.strip()), 'PROVIDER_RESULT_NOT_USABLE')
                    require(bool(body['slots'].get('category')), 'CATEGORY_EXTRACTION_EMPTY')
                    if products:
                        require(vector_search._model is not None and vector_search._collection is not None and
                                all('_similarity_score' in p for p in products), 'SOURCE_MATCHING_FALLBACK')
                        with engine.connect() as connection:
                            from sqlalchemy import text
                            for product in products:
                                found = connection.execute(text('SELECT price FROM products WHERE product_id=:id'), {'id': product['product_id']}).first()
                                require(found is not None and float(found[0]) == float(product['price']), 'RECOMMENDATION_SQL_ID_PRICE_MISMATCH')
                        require(len(products) <= 5 and len(set(entry['product_ids'])) == len(products), 'INVALID_RECOMMENDATION_IDS')
                    print(json.dumps({'phase': 'BASELINE_CHAT', 'turn': turn, 'action': entry['action'], 'product_count': len(products),
                                      'provider_claims': entry['provider_claims_after']}), file=progress, flush=True)
                require(state.turn_count == 5 and any(t['product_ids'] for t in receipt['turns']), 'FIVE_TURN_OR_REAL_SEARCH_NOT_OBSERVED')
                require('brand' not in state.hard_constraint_slots and 'color' not in state.hard_constraint_slots, 'SOFT_PREFERENCES_BECAME_HARD')
                require(state.slots.get('brand') and state.slots.get('color'), 'LATER_PREFERENCES_NOT_RETAINED')
        receipt.update(result='PASS', source_matching_real=True, context_same_across_five_turns=True,
                       index_stage_path=str(stage), index_manifest_sha256=hashlib.sha256((stage / 'manifest.json').read_bytes()).hexdigest(),
                       sql_select_count=len(selects), provider_calls=client.safe_calls, budget_after=client.budget.summary(),
                       limits='Real five-field source HTTP/SQL/embedding/rank/Qwen/slots. Synthetic messages only; reply hash, no raw reply/prompt/native error/credential. USD baseline fixed26k estimate, category L2 threshold issue and FB04 limitations retained. Not target VND/catalog sync, ownership/auth, restart context persistence, timeout exactly-once, relevance labels, P@5/PRS or whole web E2E.')
    except Exception as error:
        receipt.update(result='FAIL', error_type=type(error).__name__,
                       limits='Stop on first unresolved result, no repeat POST/automatic retry; partial observations retained, not baseline PASS.')
        if client:
            receipt['budget_after'] = client.budget.summary()
            receipt['provider_calls'] = client.safe_calls
    finally:
        if server: server.should_exit = True
        if worker: worker.join(timeout=10)
        if listener: listener.close()
        if engine: engine.dispose()
        if client: client.close()
        evidence.write_text(json.dumps(receipt, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
        print(json.dumps({'result': receipt['result'], 'turns_observed': len(receipt['turns']), 'budget_after': receipt.get('budget_after')}), file=progress, flush=True)
    return 0 if receipt['result'] == 'PASS' else 1


if __name__ == '__main__':
    sys.exit(main())
