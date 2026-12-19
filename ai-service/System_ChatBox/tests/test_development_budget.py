from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
import tempfile
import unittest
from copy import deepcopy

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from src.development_budget import BudgetBlocked, DevelopmentBudget

META = {'limit': '0.10', 'limit_remaining': '0.092', 'limit_reset': None}
ENDPOINTS = {'id': 'qwen/qwen3.8-27b', 'endpoints': [{
    'tag': 'near-ai/fp8', 'model_id': 'qwen/qwen3.8-27b', 'status': 0,
    'context_length': 262144, 'max_completion_tokens': 65536,
    'supported_parameters': ['max_tokens', 'reasoning', 'temperature'],
    'pricing': {'prompt': '0.00000004', 'completion': '0.00000135', 'input_cache_read': '0.000000018', 'discount': 0}}]}


class DevelopmentBudgetTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / 'budget.sqlite'
        self.budget = DevelopmentBudget(self.path)

    def test_key_limit_and_reset_required_before_reservation(self):
        for changes in ({'limit': '2'}, {'limit_reset': 'daily'}, {'limit_reset': 'monthly'},
                        {'limit_remaining': '0'}, {'limit_remaining': '1'}, {'limit': 'NaN'}):
            with self.subTest(changes=changes), self.assertRaises(BudgetBlocked):
                self.budget.reserve(dict(META, **changes))
        self.assertEqual(self.budget.summary()['claims'], 0)

    def test_twenty_claims_count_across_restart(self):
        for _ in range(20):
            claim = DevelopmentBudget(self.path).reserve(META)
            self.budget.complete(claim, '0.001')
        with self.assertRaisesRegex(BudgetBlocked, 'REQUEST_LIMIT_REACHED'):
            DevelopmentBudget(self.path).reserve(META)
        self.assertEqual(self.budget.summary()['actual_reported_usd'], '0.020')

    def test_unknown_blocks_restart_and_no_automatic_retry(self):
        claim = self.budget.reserve(META)
        self.budget.unknown(claim)
        with self.assertRaisesRegex(BudgetBlocked, 'UNRESOLVED'):
            DevelopmentBudget(self.path).reserve(META)
        self.assertEqual(self.budget.summary()['claims'], 1)

    def test_crash_after_claim_also_blocks_restart(self):
        self.budget.reserve(META)
        with self.assertRaisesRegex(BudgetBlocked, 'UNRESOLVED'):
            DevelopmentBudget(self.path).reserve(META)

    def test_single_inflight_under_concurrency(self):
        def claim(_):
            try: return DevelopmentBudget(self.path).reserve(META)
            except BudgetBlocked: return None
        with ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(claim, range(4)))
        self.assertEqual(sum(r is not None for r in results), 1)

    def test_total_budget_and_excess_reported_cost_stop_batch(self):
        claim = self.budget.reserve(META)
        with self.assertRaisesRegex(BudgetBlocked, 'EXCEEDS_RESERVATION'):
            self.budget.complete(claim, '0.11')
        with self.assertRaisesRegex(BudgetBlocked, 'UNRESOLVED'):
            self.budget.reserve(META)

    def test_exact_total_budget_exhausted(self):
        metadata = dict(META, limit_remaining='0.10')
        self.budget.complete(self.budget.reserve(metadata), '0.06')
        self.budget.complete(self.budget.reserve(metadata), '0.04')
        with self.assertRaisesRegex(BudgetBlocked, 'EXHAUSTED'):
            self.budget.reserve(metadata)

    def test_missing_cost_cannot_release_claim(self):
        claim = self.budget.reserve(META)
        with self.assertRaises(BudgetBlocked): self.budget.complete(claim, None)
        with self.assertRaisesRegex(BudgetBlocked, 'UNRESOLVED'): self.budget.reserve(META)

    def test_larger_key_allowed_only_with_verified_whole_context_bound(self):
        claim = self.budget.reserve(dict(META, limit='2', limit_remaining='1.99'), ENDPOINTS)
        self.budget.complete(claim, '0.001')
        self.assertEqual(self.budget.summary()['claims'], 1)
        with self.assertRaises(BudgetBlocked): self.budget.reserve(dict(META, limit='2'))

    def test_changed_endpoint_or_extra_billing_component_blocks_before_claim(self):
        for field, value in (('context_length', 1000000), ('status', -2), ('model_id', 'other'),
                             ('max_completion_tokens', 400), ('supported_parameters', [])):
            data = deepcopy(ENDPOINTS)
            data['endpoints'][0][field] = value
            with self.subTest(field=field), self.assertRaises(BudgetBlocked): self.budget.reserve(META, data)
        for field, value in (('prompt', '0.000000041'), ('completion', '0.00000136'),
                             ('input_cache_write', '0.00000001'), ('request', '0.01')):
            data = deepcopy(ENDPOINTS)
            data['endpoints'][0]['pricing'][field] = value
            with self.subTest(field=field), self.assertRaises(BudgetBlocked): self.budget.reserve(META, data)
        self.assertEqual(self.budget.summary()['claims'], 0)

    def test_whole_context_reservation_prevents_next_cost_overshoot(self):
        claim = self.budget.reserve(dict(META, limit='2', limit_remaining='1.99'), ENDPOINTS)
        self.budget.complete(claim, '0.012')
        for _ in range(7):
            claim = self.budget.reserve(META, ENDPOINTS)
            self.budget.complete(claim, '0.012')
        with self.assertRaisesRegex(BudgetBlocked, 'EXHAUSTED'): self.budget.reserve(META, ENDPOINTS)
        self.assertEqual(self.budget.summary()['actual_reported_usd'], '0.096')


if __name__ == '__main__': unittest.main()
