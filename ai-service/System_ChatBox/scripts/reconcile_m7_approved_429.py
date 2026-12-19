"""One exact approved historical resolution; no credentials/network/inference."""
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import sqlite3
import sys

PROJECT = Path(__file__).resolve().parents[1]
ROOT = PROJECT.parent
sys.path.insert(0, str(PROJECT))
from src.development_budget import APPROVED_429_CLAIM, DevelopmentBudget


def rows(path):
    connection = sqlite3.connect(path.resolve().as_uri() + '?mode=ro', uri=True)
    try:
        connection.execute('PRAGMA query_only=ON')
        return {'policy': connection.execute('SELECT * FROM policy').fetchall(),
                'calls': connection.execute('SELECT * FROM calls ORDER BY rowid').fetchall()}
    finally:
        connection.close()


def main():
    evidence = ROOT / 'docs/verification/evidence/2026-10-17-M7'
    receipt = evidence / 'reconciliation01.json'
    if receipt.exists():
        raise RuntimeError('EXISTING_RECEIPT_NO_OVERWRITE')
    ledger = PROJECT / 'runtime-artifacts/development/qwen-budget.sqlite'
    preimage = evidence / 'preimages/qwen-budget.sqlite'
    before_sha = hashlib.sha256(ledger.read_bytes()).hexdigest()
    if before_sha != 'ad1682fda3662df06236c1db3fcff3303559ad550270c7382a5266ab824bffa8':
        raise RuntimeError('LEDGER_CHANGED_INSPECT_BEFORE_RESOLUTION')
    before = rows(ledger)
    if rows(preimage) != before or len(before['calls']) != 13:
        raise RuntimeError('LEDGER_PREIMAGE_MISMATCH')
    source = ROOT.parent / 'thesis-hub/docs/verification/evidence/2026-10-17-M7-handoff-preparation'
    budget = DevelopmentBudget(ledger)
    result = budget.reconcile_approved_429(APPROVED_429_CLAIM, source / 'manual-reconciliation-approval01.json', source / 'provider-429-review02.json')
    summary = DevelopmentBudget(ledger).summary()
    if rows(ledger) != before or summary['claims'] != 13 or summary['completed'] != 12 or summary['failed_reconciled'] != 1 or summary['unresolved'] != 0 or summary['actual_reported_usd'] != '0.001698904':
        raise RuntimeError('RESOLUTION_POSTCHECK_FAILED_STOP')
    replay = DevelopmentBudget(ledger).reconcile_approved_429(APPROVED_429_CLAIM, source / 'manual-reconciliation-approval01.json', source / 'provider-429-review02.json')
    payload = dict(recorded_utc=datetime.now(timezone.utc).isoformat(), result=result,
                   replay=replay, claim_id=APPROVED_429_CLAIM, summary=summary,
                   ledger_sha256_before=before_sha, ledger_sha256_after=hashlib.sha256(ledger.read_bytes()).hexdigest(),
                   original_calls_policy_identical=True, original_reserved_usd='0.012',
                   model_token_settlement_usd='0', accounting_outcome='FAILED_PROVIDER_429',
                   basis='Manual correlation + official policy; NOT API-verified exact billing; NOT successful chat',
                   schema_effect='One additive manual_settlements table; no original row/schema rebuild',
                   inference=False, budget_m7_approved=False)
    with receipt.open('x', encoding='utf-8') as stream:
        json.dump(payload, stream, indent=2)
    print(json.dumps(payload))


if __name__ == '__main__':
    main()
