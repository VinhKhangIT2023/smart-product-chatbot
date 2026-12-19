"""Explicit one-time activation/status of the selected B policy; no HTTP."""
import argparse
import json
from pathlib import Path
import sys

PROJECT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(PROJECT))
from src.standing_budget import StandingBudget

parser = argparse.ArgumentParser()
parser.add_argument('--action', choices=('activate', 'status'), required=True)
args = parser.parse_args()
budget = StandingBudget(PROJECT/'runtime-artifacts/development/qwen-budget.sqlite')
if args.action == 'activate':
    receipt = budget.activate(PROJECT.parents[1]/'thesis-hub/docs/verification/evidence/2026-10-17-continuous-demo/approval01.json')
else:
    receipt = budget.summary()
print(json.dumps(receipt, indent=2))
