"""Isolated SQLite fixtures only; never opens the retained provider ledger."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from pathlib import Path
import sqlite3
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from src.development_budget import APPROVED_429_CLAIM, BudgetBlocked, DevelopmentBudget

EVIDENCE = Path(__file__).resolve().parents[3] / 'thesis-hub/docs/verification/evidence/2026-10-17-M7-handoff-preparation'
APPROVAL = EVIDENCE / 'manual-reconciliation-approval01.json'
REVIEW = EVIDENCE / 'provider-429-review02.json'
META = {'limit': '0.10', 'limit_remaining': '0.10', 'limit_reset': None}


@contextmanager
def fixture_connection(path):
    connection = sqlite3.connect(path)
    try:
        with connection:
            yield connection
    finally:
        connection.close()


class ManualSettlementTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / 'fixture.sqlite'
        self.budget = DevelopmentBudget(self.path)
        with fixture_connection(self.path) as connection:
            connection.execute("INSERT INTO calls VALUES (?,'UNKNOWN','0.012',NULL)", (APPROVED_429_CLAIM,))

    def settle(self):
        return self.budget.reconcile_approved_429(APPROVED_429_CLAIM, APPROVAL, REVIEW)

    def test_settlement_keeps_original_failure_and_reservation_and_replays_after_restart(self):
        self.assertEqual(self.settle(), 'SETTLED_FAILED_PROVIDER_429')
        self.budget = DevelopmentBudget(self.path)
        self.assertEqual(self.settle(), 'ALREADY_SETTLED_FAILED_PROVIDER_429')
        summary = self.budget.summary()
        self.assertEqual((summary['claims'], summary['completed'], summary['failed_reconciled'], summary['raw_unknown'], summary['unresolved']), (1, 0, 1, 1, 0))
        self.assertEqual(summary['actual_reported_usd'], '0')
        with fixture_connection(self.path) as connection:
            self.assertEqual(connection.execute('SELECT state,reserved_usd,actual_cost_usd FROM calls').fetchall(), [('UNKNOWN', '0.012', None)])
            self.assertEqual(connection.execute('SELECT COUNT(*) FROM manual_settlements').fetchone()[0], 1)
        self.budget.complete(self.budget.reserve(META), '0.001')
        self.assertEqual(self.budget.summary()['claims'], 2)

    def test_wrong_claim_and_evidence_cannot_release_unknown(self):
        with self.assertRaisesRegex(BudgetBlocked, 'CLAIM_NOT_APPROVED'):
            self.budget.reconcile_approved_429('other', APPROVAL, REVIEW)
        changed = Path(self.temp.name) / 'changed.json'
        changed.write_bytes(APPROVAL.read_bytes() + b' ')
        with self.assertRaisesRegex(BudgetBlocked, 'EVIDENCE_CHANGED'):
            self.budget.reconcile_approved_429(APPROVED_429_CLAIM, changed, REVIEW)
        self.assertEqual(self.budget.summary()['unresolved'], 1)

    def test_stale_state_fails_closed(self):
        for state, cost, reserve in [('CLAIMED', None, '0.012'), ('COMPLETED', '0', '0.012'), ('UNKNOWN', '0.001', '0.012'), ('UNKNOWN', None, '0.02')]:
            with fixture_connection(self.path) as connection:
                connection.execute('UPDATE calls SET state=?,actual_cost_usd=?,reserved_usd=?', (state, cost, reserve))
            with self.subTest(state=state, cost=cost, reserve=reserve), self.assertRaisesRegex(BudgetBlocked, 'STALE_CALL_STATE'):
                self.settle()

    def test_other_unknown_still_blocks_after_reconciliation(self):
        with fixture_connection(self.path) as connection:
            connection.execute("INSERT INTO calls VALUES ('other','UNKNOWN','0.012',NULL)")
        self.settle()
        with self.assertRaisesRegex(BudgetBlocked, 'UNRESOLVED'):
            self.budget.reserve(META)
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'], '0.012')

    def test_concurrent_reconciliation_inserts_one_audit_row(self):
        with ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(lambda _: self.settle(), range(4)))
        self.assertEqual(results.count('SETTLED_FAILED_PROVIDER_429'), 1)
        self.assertEqual(results.count('ALREADY_SETTLED_FAILED_PROVIDER_429'), 3)

    def test_failed_audit_insert_rolls_back_and_keeps_block(self):
        with fixture_connection(self.path) as connection:
            connection.execute("CREATE TRIGGER fail_audit BEFORE INSERT ON manual_settlements BEGIN SELECT RAISE(ABORT,'fixture'); END")
        with self.assertRaises(sqlite3.IntegrityError):
            self.settle()
        self.assertEqual(DevelopmentBudget(self.path).summary()['unresolved'], 1)
        with self.assertRaisesRegex(BudgetBlocked, 'UNRESOLVED'):
            self.budget.reserve(META)

    def test_corrupt_audit_or_original_row_blocks_accounting_and_dispatch(self):
        self.settle()
        with fixture_connection(self.path) as connection:
            connection.execute("UPDATE manual_settlements SET model_token_cost_usd='0.01'")
        with self.assertRaisesRegex(BudgetBlocked, 'AUDIT_INVALID'):
            self.budget.summary()
        with self.assertRaisesRegex(BudgetBlocked, 'AUDIT_INVALID'):
            self.budget.reserve(META)


if __name__ == '__main__':
    unittest.main()
