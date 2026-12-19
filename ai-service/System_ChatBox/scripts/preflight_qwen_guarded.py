"""Read-only preflight for the approved development adapter; never inference."""
from datetime import datetime, timezone
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'System_ChatBox'))
from src.development_qwen import DevelopmentQwen


def main():
    attempt = sys.argv[1] if len(sys.argv) == 2 else '01'
    if attempt not in ('01', '02'): raise ValueError('INVALID_READ_ONLY_RECEIPT_ATTEMPT')
    evidence = ROOT / 'docs/verification/evidence/2026-10-09-A02' / ('provider-guard' + attempt + '.json')
    if evidence.exists(): raise ValueError('NO_RECEIPT_OVERWRITE')
    credential = json.load(sys.stdin)
    if set(credential) != {'key'}: raise ValueError('KEY_INPUT_SHAPE')
    client = DevelopmentQwen(credential.pop('key'), ROOT / 'System_ChatBox/runtime-artifacts/development/qwen-budget.sqlite')
    try:
        result = client.preflight()
        result.update(recorded_utc=datetime.now(timezone.utc).isoformat(), result='GUARD_PREFLIGHT_PASS',
                      limits='This command: two fresh GETs only, no POST/prompt/inference/secret overwrite. Whole endpoint context upper bound plus output600 plus 5% rounded upward reserves0.012USD; local20request/0.10USD ledger persists. Same model/OpenRouter, exact endpoint near-ai/fp8, no retry/fallback. Summary may include prior authorized inference, does not renew batch. Not quality proof.')
        evidence.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
        print(json.dumps(result), flush=True)
    finally:
        client.close()


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        print(json.dumps({'result': 'FAIL', 'error_type': type(error).__name__, 'inference': 'NOT_RUN'}), flush=True)
        sys.exit(1)
