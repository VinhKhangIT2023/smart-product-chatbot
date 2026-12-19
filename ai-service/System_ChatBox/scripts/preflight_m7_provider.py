"""Exactly two authenticated metadata GETs. No POST, renewal or key changes."""
from datetime import datetime, timezone
import hashlib
import importlib.metadata
import json
from pathlib import Path
import sys

PROJECT = Path(__file__).resolve().parents[1]
ROOT = PROJECT.parent
sys.path.insert(0, str(PROJECT))
from src.development_qwen import DevelopmentQwen
from src.development_budget import BudgetBlocked, ENDPOINT, bounded_endpoint_cost, bounded_key_remaining


def main():
    out = ROOT / 'docs/verification/evidence/2026-10-17-M7/provider-preflight01.json'
    if out.exists():
        raise RuntimeError('NO_RECEIPT_OVERWRITE')
    ledger = PROJECT / 'runtime-artifacts/development/qwen-budget.sqlite'
    before = hashlib.sha256(ledger.read_bytes()).hexdigest()
    secret = json.load(sys.stdin)
    if set(secret) != {'key'}:
        raise RuntimeError('INVALID_LOCAL_INPUT')
    client = DevelopmentQwen(secret.pop('key'), ledger)
    result = dict(recorded_utc=datetime.now(timezone.utc).isoformat(), inference=False,
                  sdk=importlib.metadata.version('openai'), store_schema_decrypt_bounds_valid=True,
                  ledger_sha256_before=before, get_limit=2, post_count=0,
                  model='qwen/qwen3.8-27b', endpoint=ENDPOINT)
    try:
        key = client._metadata('/key')
        endpoints = client._metadata('/models/qwen/qwen3.8-27b/endpoints')
        selected = [e for e in endpoints.get('endpoints', []) if e.get('tag') == ENDPOINT]
        result['endpoint_metadata'] = [{k: e.get(k) for k in ('tag', 'model_id', 'status', 'context_length', 'max_completion_tokens', 'supported_parameters', 'pricing')} for e in selected]
        result['key_remaining_usd'] = str(bounded_key_remaining(key))
        result['whole_context_reserved_usd'] = str(bounded_endpoint_cost(endpoints))
        result['guard_result'] = 'PASS_METADATA_ONLY'
    except BudgetBlocked as error:
        result['guard_result'] = str(error)
    finally:
        client.close()
    result['ledger_sha256_after'] = hashlib.sha256(ledger.read_bytes()).hexdigest()
    result['ledger_unchanged'] = before == result['ledger_sha256_after']
    result['batch'] = client.budget.summary()
    with out.open('x', encoding='utf-8') as stream:
        json.dump(result, stream, indent=2)
    print(json.dumps(result))


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        print(json.dumps({'result': 'FAIL', 'safe_error_type': type(error).__name__, 'inference': False}))
        sys.exit(1)
