"""Explicit one-time operator action after approval; no network or inference."""
from pathlib import Path
import hashlib
import json
import sys

PROJECT=Path(__file__).resolve().parents[1]
ROOT=PROJECT.parent
sys.path.insert(0,str(PROJECT))
from src.development_budget import DevelopmentBudget
from src.m7_budget_scope import activate,GRANT

def main():
    out=ROOT/'docs/verification/evidence/2026-10-17-M7/session01.json'
    if out.exists():raise RuntimeError('M7_SESSION_RECEIPT_EXISTS_NO_RENEWAL')
    approval=ROOT.parent/'thesis-hub/docs/verification/evidence/2026-10-17-M7/user-approval01.json'
    budget=DevelopmentBudget(PROJECT/'runtime-artifacts/development/qwen-budget.sqlite')
    before=budget.summary()
    if before['claims']!=13 or before['unresolved'] or before['failed_reconciled']!=1:raise RuntimeError('M7_LEDGER_BASELINE_CHANGED')
    baseline=json.loads((ROOT.parent/'web-platform/docs/verification/evidence/2026-10-17-M7/baseline01.json').read_text(encoding='utf-8-sig'))
    counts=next(x for x in baseline['databases']['thesis_web'] if x['kind']=='counts')
    if counts['conversations'] or counts['turns']:raise RuntimeError('M7_WEB_BASELINE_CHANGED_INSPECT_FIRST')
    grant=activate(budget,approval)
    result=dict(grant=GRANT,approval_sha256=grant[1],started_at_utc=grant[2],expires_at_utc=grant[3],
                max_requests=grant[4],budget_usd=grant[5],max_web_turns=12,max_conversations=4,
                conversation_baseline=counts['max_conversation_id'],turn_baseline=counts['max_turn_id'],
                old_policy_unchanged=True,old_claims=13,model='qwen/qwen3.8-27b',endpoint='near-ai/fp8',
                inference=False,auto_renew=False,before=before)
    with out.open('x',encoding='utf-8') as stream:json.dump(result,stream,indent=2)
    print(json.dumps(result))

if __name__=='__main__':main()
