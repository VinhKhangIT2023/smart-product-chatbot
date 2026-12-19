from concurrent.futures import ThreadPoolExecutor
from datetime import datetime,timedelta,timezone
from decimal import Decimal
from pathlib import Path
import tempfile
import sqlite3
import threading
import time
import unittest
from aiu04.guard import CallSpec
from aiu04.shared_accounting import create_fixture
from aiu06.legacy_standing_budget import StandingBudget as Candidate
from src.development_budget import BudgetBlocked
from test_aiu04_provider import metadata as endpoint

def metadata():return dict(limit='1',limit_remaining='1',is_management_key=False)


class CompatibleReaderTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.now=datetime(2026,10,28,tzinfo=timezone.utc)
        self.path=Path(self.temp.name)/'shared.sqlite'
        self.shared=create_fixture(self.path,lambda:self.now)
        self.reader=Candidate(self.path,clock=lambda:self.now)
        self.specs=[CallSpec('extraction',synthetic_bound='0.014'),CallSpec('verifier',synthetic_bound='0.016')]

    def test_new_branch_reservations_reduce_legacy_admission_and_call_slots(self):
        self.shared.reserve(self.specs,key_remaining='1')
        summary=self.reader.summary();self.assertEqual(summary['branch_reserved_usd'],'0.030');self.assertEqual(summary['claims'],2)
        self.assertEqual(Decimal(summary['available_usd']),Decimal('.270'))

    def test_legacy_fresh_key_check_subtracts_new_reserved_liability(self):
        self.shared.reserve(self.specs,key_remaining='1')
        with self.assertRaisesRegex(BudgetBlocked,'KEY_QUOTA'):
            self.reader.reserve(dict(limit='1',limit_remaining='0.030',is_management_key=False),endpoint())

    def test_mixed_old_and_new_callers_cannot_overspend_under_concurrency(self):
        def reserve(i):
            try:
                if i%2:return self.reader.reserve(metadata(),endpoint())
                return self.shared.reserve(self.specs,key_remaining='1')
            except BudgetBlocked:return None
        with ThreadPoolExecutor(max_workers=6) as pool: results=list(pool.map(reserve,range(40)))
        self.assertTrue(any(results));summary=self.reader.summary()
        held=Decimal(summary['branch_reserved_usd'])+Decimal(summary['unresolved_reserved_usd'])
        self.assertLessEqual(held,Decimal('.30'));self.assertLessEqual(summary['claims'],200)
        self.assertEqual(Decimal(self.shared.summary()['available_usd']),Decimal(summary['available_usd']))

    def test_unknown_and_reserved_from_yesterday_survive_candidate_restart(self):
        _,ids=self.shared.reserve(self.specs,key_remaining='1');self.shared.dispatch(ids['extraction']);self.shared.unknown(ids['extraction'])
        self.now+=timedelta(days=1)
        summary=Candidate(self.path,clock=lambda:self.now).summary()
        self.assertEqual(summary['unresolved_reserved_usd'],'0.014');self.assertEqual(summary['branch_reserved_usd'],'0.016')
        self.assertEqual(summary['claims'],0)

    def test_historical_outside_policy_is_kept_and_cannot_bypass_budget(self):
        with self.shared.legacy._connect() as db:db.execute("INSERT INTO calls VALUES('SYNTHETIC_OUTSIDE','UNKNOWN','1.99',NULL)")
        self.assertEqual(self.reader.summary()['historical_outside_policy_usd'],'1.99')
        with self.assertRaisesRegex(BudgetBlocked,'BUDGET'):self.reader.reserve(metadata(),endpoint())

    def test_immediate_transaction_is_a_barrier_for_both_old_and_new_reservations(self):
        gate=sqlite3.connect(self.path);gate.execute('BEGIN IMMEDIATE')
        events=[threading.Event(),threading.Event()]
        def old_call():events[0].set();return self.reader.reserve(metadata(),endpoint())
        def new_call():events[1].set();return self.shared.reserve(self.specs,key_remaining='1')
        with ThreadPoolExecutor(max_workers=2) as pool:
            old=pool.submit(old_call);new=pool.submit(new_call)
            try:
                self.assertTrue(all(event.wait(1) for event in events));time.sleep(.05)
                self.assertFalse(old.done());self.assertFalse(new.done())
                self.assertEqual(gate.execute("SELECT COUNT(*) FROM calls WHERE state='CLAIMED'").fetchone()[0],0)
            finally:gate.rollback();gate.close()
            self.assertTrue(old.result(timeout=5));self.assertTrue(new.result(timeout=5))


if __name__=='__main__':unittest.main()
