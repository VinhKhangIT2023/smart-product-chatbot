from datetime import datetime, timedelta, timezone
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from src.development_budget import BudgetBlocked, DevelopmentBudget
from src.m7_budget_scope import activate, GRANT, scope
from test_development_budget import META, ENDPOINTS

APPROVAL = Path(__file__).resolve().parents[3] / 'thesis-hub/docs/verification/evidence/2026-10-17-M7/user-approval01.json'


class M7BudgetScopeTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / 'fixture.sqlite'
        self.old = DevelopmentBudget(self.path)
        self.old.complete(self.old.reserve(META, ENDPOINTS), '0.001')
        self.started = datetime.now(timezone.utc)
        self.grant = activate(self.old, APPROVAL, now=self.started)
        self.budget = DevelopmentBudget(self.path, grant_id=GRANT)

    def test_preserves_old_policy_claim_and_no_restart_renewal(self):
        self.assertEqual(activate(self.old, APPROVAL, now=self.started + timedelta(days=3)), self.grant)
        summary = DevelopmentBudget(self.path, grant_id=GRANT).summary()
        self.assertEqual((summary['claims'], summary['total_claims'], summary['actual_reported_usd']), (0, 1, '0'))
        self.assertEqual((summary['completed'],summary['total_completed'],summary['raw_unknown'],summary['total_raw_unknown']),(0,1,0,0))
        with self.old._connect() as connection:
            self.assertEqual(connection.execute('SELECT request_limit,budget_usd FROM policy').fetchone(), (20, '0.10'))
        with self.assertRaisesRegex(BudgetBlocked, 'SHARED_GRANT_REQUIRED'):
            self.old.reserve(META, ENDPOINTS)

    def test_twenty_four_new_calls_in_same_ledger_then_block(self):
        for _ in range(24):
            self.budget.complete(self.budget.reserve(META, ENDPOINTS), '0.001')
        with self.assertRaisesRegex(BudgetBlocked, 'REQUEST_LIMIT_REACHED'):
            DevelopmentBudget(self.path, grant_id=GRANT).reserve(META, ENDPOINTS)
        summary = self.budget.summary()
        self.assertEqual((summary['claims'], summary['total_claims'], summary['actual_reported_usd']), (24, 25, '0.024'))

    def test_expiry_boundary_is_absolute(self):
        with self.budget._connect() as connection:
            self.assertFalse(scope(connection, GRANT, [], now=self.started + timedelta(minutes=179))['expired'])
            self.assertTrue(scope(connection, GRANT, [], now=self.started + timedelta(minutes=180))['expired'])
        with patch('src.m7_budget_scope.datetime') as clock:
            clock.fromisoformat = datetime.fromisoformat
            clock.now.return_value = self.started + timedelta(minutes=180)
            with self.assertRaisesRegex(BudgetBlocked, 'SESSION_EXPIRED'):
                self.budget.reserve(META, ENDPOINTS)

    def test_unknown_blocks_every_client_after_restart(self):
        claim = self.budget.reserve(META, ENDPOINTS)
        self.budget.unknown(claim)
        for grant in [GRANT, None]:
            with self.assertRaisesRegex(BudgetBlocked, 'UNRESOLVED'):
                DevelopmentBudget(self.path, grant_id=grant).reserve(META, ENDPOINTS)

    def test_concurrent_calls_share_one_inflight(self):
        def reserve(_):
            try:
                return DevelopmentBudget(self.path, grant_id=GRANT).reserve(META, ENDPOINTS)
            except BudgetBlocked:
                return None
        with ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(reserve, range(4)))
        self.assertEqual(sum(value is not None for value in results), 1)


if __name__ == '__main__':
    unittest.main()
