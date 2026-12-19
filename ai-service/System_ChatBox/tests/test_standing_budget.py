from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from src.standing_budget import StandingBudget, POLICY
from src.development_budget import BudgetBlocked, DevelopmentBudget
from test_development_budget import META, ENDPOINTS


class StandingBudgetTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.path = Path(temporary.name)/'ledger.sqlite'
        self.at = datetime(2026, 10, 17, 16, 59, 58, tzinfo=timezone.utc)
        self.approval = Path(temporary.name)/'approval.json'
        self.approval.write_text(json.dumps(dict(approved=True, policy=POLICY,
            max_web_turns_per_day=100, max_inference_http_per_day=200,
            daily_budget_usd='0.30', lifetime_budget_usd='2.00', timezone='Asia/Ho_Chi_Minh',
            member_turns_per_minute=5, guest_turns_per_minute=2, max_output_tokens=600,
            failure_threshold=3, cooldown_seconds=60)), encoding='utf-8')
        self.budget = self.restart()
        self.budget.activate(self.approval)
        self.metadata = dict(META, limit='2', limit_remaining='1.99')

    def restart(self):
        return StandingBudget(self.path, clock=lambda: self.at)

    def call(self, cost='0.001'):
        claim = self.budget.reserve(self.metadata, ENDPOINTS)
        self.budget.complete(claim, cost)
        return claim

    def test_midnight_vietnam_resets_only_day_not_lifetime_or_unknown(self):
        self.call('0.010')
        pending = self.budget.reserve(self.metadata, ENDPOINTS)
        self.budget.unknown(pending)
        self.at += timedelta(seconds=3)
        summary = self.restart().summary()
        self.assertEqual(summary['local_day'], '2026-10-18')
        self.assertEqual(summary['claims'], 0)
        self.assertEqual(summary['total_claims'], 2)
        self.assertEqual(summary['total_actual_reported_usd'], '0.010')
        self.assertEqual(summary['unresolved_reserved_usd'], '0.012')
        self.assertEqual(summary['available_usd'], '0.288')
        self.call()

    def test_200_calls_including_failed_calls_persist_across_restart(self):
        for _ in range(200):self.call('0.00001')
        with self.assertRaisesRegex(BudgetBlocked, 'DAILY_CALL_LIMIT'):
            self.restart().reserve(self.metadata, ENDPOINTS)
        self.assertEqual(self.restart().summary()['claims'], 200)

    def test_daily_and_lifetime_limits_hold_across_days(self):
        for _ in range(25):self.call('0.012')
        with self.assertRaisesRegex(BudgetBlocked, 'BUDGET_EXHAUSTED'):
            self.budget.reserve(self.metadata, ENDPOINTS)
        for _ in range(5):
            self.at += timedelta(days=1)
            for _ in range(25):self.call('0.012')
        self.at += timedelta(days=1)
        for _ in range(16):self.call('0.012')
        with self.assertRaisesRegex(BudgetBlocked, 'BUDGET_EXHAUSTED'):
            self.restart().reserve(self.metadata, ENDPOINTS)
        self.assertEqual(self.restart().summary()['total_actual_reported_usd'], '1.992')
        self.budget.activate(self.approval)
        self.assertEqual(self.budget.summary()['total_actual_reported_usd'], '1.992')

    def test_unknown_retains_bound_and_does_not_globally_lock(self):
        claim = self.budget.reserve(self.metadata, ENDPOINTS)
        self.budget.unknown(claim)
        self.call()
        self.assertEqual(self.budget.summary()['unresolved'], 1)
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'], '0.012')

    def test_three_failures_cooldown_is_durable_no_auto_retry(self):
        for _ in range(3):
            claim = self.budget.reserve(self.metadata, ENDPOINTS)
            self.budget.unknown(claim)
            self.budget.unknown(claim) # Duplicate callback cannot add failures.
        with self.assertRaisesRegex(BudgetBlocked, 'COOLDOWN'):
            self.restart().reserve(self.metadata, ENDPOINTS)
        self.at += timedelta(seconds=60)
        self.call()
        self.assertEqual(self.budget.summary()['failures'], 0)
        self.assertEqual(self.budget.summary()['total_claims'], 4)

    def test_crash_claim_retains_reservation_after_restart(self):
        self.budget.reserve(self.metadata, ENDPOINTS)
        summary=self.restart().summary()
        self.assertEqual(summary['available_usd'], '0.288')
        self.assertEqual(summary['unresolved'], 1)

    def test_atomic_reservations_cannot_exceed_daily_budget(self):
        def reserve(_):
            try:return self.restart().reserve(self.metadata, ENDPOINTS)
            except BudgetBlocked:return None
        with ThreadPoolExecutor(max_workers=4) as pool:
            claims=list(pool.map(reserve, range(30)))
        self.assertEqual(sum(claim is not None for claim in claims),25)
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'],'0.300')

    def test_old_clients_cannot_spend_beside_standing_policy(self):
        with self.assertRaisesRegex(BudgetBlocked, 'NO_LEGACY_SPEND'):
            DevelopmentBudget(self.path).reserve(self.metadata, ENDPOINTS)

    def test_approval_change_cannot_reset_or_expand_budget(self):
        self.call()
        body=json.loads(self.approval.read_text())
        body['lifetime_budget_usd']='5.00'
        self.approval.write_text(json.dumps(body))
        with self.assertRaisesRegex(BudgetBlocked, 'APPROVAL_INVALID'):
            self.budget.activate(self.approval)

    def test_two_call_admission_requires_both_reservations(self):
        for _ in range(24):self.call('0.012')
        with self.assertRaisesRegex(BudgetBlocked, 'BUDGET_EXHAUSTED'):
            self.budget.admit_turn('0.012')

    def test_unsafe_cost_halts_all_future_calls(self):
        claim=self.budget.reserve(self.metadata, ENDPOINTS)
        with self.assertRaisesRegex(BudgetBlocked,'EXCEEDS_RESERVATION'):
            self.budget.complete(claim,'0.013')
        with self.assertRaisesRegex(BudgetBlocked,'COST_BOUND_VIOLATION'):
            self.budget.reserve(self.metadata, ENDPOINTS)

    def test_sdk_observation_is_persisted_without_prompt_or_key(self):
        import httpx
        from src.development_qwen import DevelopmentQwen
        def handle(request):
            if request.method=='GET':
                return httpx.Response(200,json={'data':self.metadata if request.url.path.endswith('/key') else ENDPOINTS})
            return httpx.Response(200,json=dict(id='synthetic-standing-id',object='chat.completion',created=1,
                model='qwen/qwen3.8-27b',provider='Near AI',
                choices=[dict(index=0,finish_reason='stop',message=dict(role='assistant',content='synthetic reply'))],
                usage=dict(prompt_tokens=10,completion_tokens=5,total_tokens=15,cost=0.00001)))
        client=DevelopmentQwen('synthetic-test-key',self.path,budget=self.budget,transport=httpx.MockTransport(handle))
        try:
            client.create(model='qwen/qwen3.8-27b',messages=[dict(role='user',content='synthetic private prompt')],max_tokens=500)
        finally:client.close()
        with self.budget._connect() as connection:
            records=connection.execute('SELECT observation_json FROM standing_calls').fetchall()
        self.assertEqual(len(records),1)
        safe=json.loads(records[0][0]);self.assertEqual(safe['generation_id'],'synthetic-standing-id')
        self.assertEqual(safe['actual_cost_usd'],'1e-05')
        self.assertNotIn('synthetic private prompt',records[0][0]);self.assertNotIn('synthetic-test-key',records[0][0])


if __name__=='__main__':unittest.main()
