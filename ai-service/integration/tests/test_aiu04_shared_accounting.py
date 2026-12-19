from concurrent.futures import ThreadPoolExecutor
from datetime import datetime,timedelta,timezone
from decimal import Decimal
from pathlib import Path
import tempfile
import unittest
from aiu04.shared_accounting import create_fixture,SharedAccountingFixture
from aiu04.guard import CallSpec
from src.development_budget import BudgetBlocked


class SharedTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.now=datetime(2026,10,28,tzinfo=timezone.utc)
        self.path=Path(self.temp.name)/'shared-fixture.sqlite'
        self.ledger=create_fixture(self.path,lambda:self.now)
        self.specs=[CallSpec('extraction',synthetic_bound='0.014'),CallSpec('verifier',synthetic_bound='0.016')]

    def test_whole_branch_reserve_split_settle_and_release_not_fake_call(self):
        branch,ids=self.ledger.reserve(self.specs,key_remaining='1')
        self.assertEqual(self.ledger.summary()['branch_reserved_usd'],'0.030')
        self.assertEqual(self.ledger.summary()['claims'],2)
        self.ledger.dispatch(ids['extraction']);self.ledger.settle(ids['extraction'],'0.001')
        self.ledger.release(branch)
        summary=self.ledger.summary();self.assertEqual(summary['claims'],1)
        self.assertEqual(summary['branch_reserved_usd'],'0');self.assertEqual(summary['actual_reported_usd'],'0.001')
        with self.ledger.legacy._connect() as db:
            self.assertEqual(db.execute('SELECT state FROM calls').fetchall(),[('COMPLETED',)])

    def test_concurrency_reserves_at_most_daily_cap_and_restart_keeps_holds(self):
        def reserve(_):
            try:return self.ledger.reserve(self.specs,key_remaining='1')
            except BudgetBlocked:return None
        with ThreadPoolExecutor(max_workers=8) as pool:results=list(pool.map(reserve,range(15)))
        self.assertEqual(sum(r is not None for r in results),10)
        reopened=SharedAccountingFixture(self.path,clock=lambda:self.now)
        self.assertEqual(Decimal(reopened.summary()['branch_reserved_usd']),Decimal('.30'))

    def test_unknown_and_old_outside_policy_liabilities_survive_next_day(self):
        with self.ledger.legacy._connect() as db:
            db.execute("INSERT INTO calls VALUES('SYNTHETIC_OLD_UNKNOWN','UNKNOWN','0.012',NULL)")
        branch,ids=self.ledger.reserve(self.specs,key_remaining='1')
        self.ledger.dispatch(ids['extraction']);self.ledger.unknown(ids['extraction']);self.ledger.release(branch)
        self.now+=timedelta(days=1)
        summary=self.ledger.summary()
        self.assertEqual(summary['historical_outside_policy_usd'],'0.012')
        self.assertEqual(summary['unresolved_reserved_usd'],'0.014')
        with self.ledger.legacy._connect() as db:
            self.assertEqual(db.execute("SELECT state,reserved_usd FROM calls WHERE request_id='SYNTHETIC_OLD_UNKNOWN'").fetchone(),('UNKNOWN','0.012'))

    def test_reader_upgrade_gate_is_real_old_reader_ignores_reserved(self):
        self.ledger.reserve(self.specs,key_remaining='1')
        with self.ledger.legacy._connect() as db:old=self.ledger.legacy._summary(db)
        new=self.ledger.summary()
        self.assertEqual(Decimal(old['available_usd'])-Decimal(new['available_usd']),Decimal('.030'))
        self.assertEqual(new['claims']-old['claims'],2)

    def test_key_quota_and_daily_call_slots_include_reservations(self):
        with self.assertRaisesRegex(BudgetBlocked,'KEY_QUOTA'):self.ledger.reserve(self.specs,key_remaining='0.029')
        with self.ledger.legacy._connect() as db:
            for i in range(199):
                db.execute("INSERT INTO calls VALUES(?,'COMPLETED','0.001','0')",(str(i),))
                db.execute('INSERT INTO standing_calls VALUES(?,?,?,?,NULL)',(str(i),'CONTINUOUS-B-2026-10-17',self.now.isoformat(),'2026-10-28'))
        with self.assertRaisesRegex(BudgetBlocked,'CAP_BLOCKED'):self.ledger.reserve(self.specs,key_remaining='1')

    def test_cannot_open_actual_or_unlabeled_ledger(self):
        with self.assertRaisesRegex(BudgetBlocked,'REAL_LEDGER_NOT_AUTHORIZED'):SharedAccountingFixture(Path('D:/not-authorized.sqlite'))
