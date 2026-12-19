"""Exact approved liabilities on ledger copies; no provider or real writes."""
from contextlib import closing
from copy import deepcopy
from datetime import datetime,timezone,timedelta
from decimal import Decimal
import importlib.util
import json
from pathlib import Path
import shutil
import sqlite3
import sys
import tempfile
import unittest
from unittest.mock import patch

from aiu06 import conservative_dialogue as c
from aiu06.legacy_standing_budget import StandingBudget as Legacy
from aiu04.shared_accounting import SharedBudget, LABEL
from aiu04.guard import CallSpec
from src.development_budget import BudgetBlocked
from continuous_demo.budget import DailyBudget
from continuous_demo.authorization import ContinuousGrant
from aiu04.guard import GuardError

AI=Path(__file__).resolve().parents[2]
BASELINE=AI.parent/'thesis-hub/tmp/demo-smooth-20261120/ledger-before.sqlite'
NOW=datetime(2026,11,20,14,tzinfo=timezone.utc)


def add_audit(db):
    packet=c.scope()
    for row in packet['rows']:
        c.require(db.execute(c.RAW_SQL,(row[5],)).fetchall()==[tuple(row)],'RAW_CHANGED_BEFORE_APPLY')
    db.execute(c.DDL)
    db.executemany('INSERT INTO '+c.TABLE+' VALUES(?,?,?,?,?,?)',c.expected_audit(packet))


class AccountingTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.path=Path(self.temp.name)/'copy.sqlite';shutil.copy2(BASELINE,self.path)
        self.db=sqlite3.connect(self.path);self.addCleanup(self.db.close)
        self.now=NOW

    def summary(self,reader=SharedBudget):
        if reader in (SharedBudget,DailyBudget):
            return reader(self.path,clock=lambda:self.now,authorize_live=lambda:None).summary()
        obj=reader.__new__(reader);obj.path=self.path;obj.clock=lambda:self.now
        return obj._summary(self.db)

    def test_apply_preserves_raw_and_available_and_adds_only_full_liability(self):
        before=self.summary();raw=[self.db.execute(c.RAW_SQL,(r[5],)).fetchall() for r in c.scope()['rows']]
        add_audit(self.db);self.db.commit();after=self.summary()
        self.assertEqual(after['unresolved_reserved_usd'],'0.000')
        self.assertEqual(after['unresolved'],0)
        self.assertEqual(Decimal(after['unverified_key_liability_usd']),Decimal('0.042'))
        self.assertEqual(Decimal(after['total_conservative_charged_usd']),Decimal('0.042'))
        self.assertLessEqual(Decimal(after['available_usd']),Decimal(before['available_usd']))
        for key in ('claims','total_claims','actual_reported_usd','total_actual_reported_usd'):
            self.assertEqual(after[key],before[key],key)
        self.assertEqual(raw,[self.db.execute(c.RAW_SQL,(r[5],)).fetchall() for r in c.scope()['rows']])
        self.assertEqual(self.summary(),after)

    def test_standalone_legacy_shared_and_daily_readers_preserve_actuals(self):
        def load(name,path):
            spec=importlib.util.spec_from_file_location(name,path);module=importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module);return module
        with patch.dict(sys.modules,{'src.conservative_dialogue':load('src.conservative_dialogue',AI/'System_ChatBox/src/conservative_dialogue.py'),
                                    'src.conservative_pillow':load('src.conservative_pillow',AI/'System_ChatBox/src/conservative_pillow.py'),
                                    'src.provider_rejections':load('src.provider_rejections',AI/'System_ChatBox/src/provider_rejections.py')}):
            helper=load('src.conservative_accounting',AI/'System_ChatBox/src/conservative_accounting.py')
            with patch.dict(sys.modules,{'src.conservative_accounting':helper}):
                standalone=load('standalone_accounting_test',AI/'System_ChatBox/src/standing_budget.py').StandingBudget
                before={r:self.summary(r) for r in (standalone,Legacy,SharedBudget,DailyBudget)}
                add_audit(self.db);self.db.commit()
                for reader in before:
                    after=self.summary(reader)
                    self.assertEqual(after['unresolved'],0)
                    for key in ('claims','total_claims','actual_reported_usd','total_actual_reported_usd'):
                        self.assertEqual(after[key],before[reader][key])
                    self.assertLessEqual(Decimal(after['available_usd']),Decimal(before[reader]['available_usd']))
                    self.assertEqual(Decimal(helper.key_liability(after)),Decimal('0.042'))

    def test_other_unknown_still_blocks_admission(self):
        add_audit(self.db)
        policy=c.scope()['rows'][0][10]
        self.db.execute("INSERT INTO calls VALUES('unrelated','UNKNOWN','0.016',NULL)")
        self.db.execute('INSERT INTO standing_calls VALUES(?,?,?,?,NULL)',('unrelated',policy,NOW.isoformat(),'2026-11-20'))
        self.db.commit()
        budget=DailyBudget(self.path,clock=lambda:self.now,authorize_live=lambda:None)
        self.assertEqual(budget.local_admission(),dict(available=False,code='LIVE_LEDGER_DRAIN_REQUIRED'))
        self.assertEqual(Decimal(budget.summary()['unresolved_reserved_usd']),Decimal('0.016'))

    def test_unresolved_is_rejected_before_new_reservation_or_dispatch(self):
        budget=DailyBudget(self.path,clock=lambda:self.now,authorize_live=lambda:None)
        self.assertEqual(budget.local_admission()['code'],'LIVE_LEDGER_DRAIN_REQUIRED')
        # The concrete guard's existing turn binding is irrelevant to this
        # early drain condition; this avoids authorizing a real turn in tests.
        obj=object.__new__(ContinuousGrant);obj._turn=lambda:dict()
        summary=budget.summary()
        with self.assertRaisesRegex(GuardError,'LIVE_LEDGER_DRAIN_REQUIRED'):obj.authorize_reserve(self.db,[],summary)
        with self.assertRaisesRegex(GuardError,'LIVE_LEDGER_DRAIN_REQUIRED'):obj.authorize_dispatch(self.db,'none',summary)
        add_audit(self.db);self.db.commit()
        self.assertTrue(budget.local_admission()['available'])

    def test_tampered_partial_or_other_audit_fails_closed(self):
        add_audit(self.db);self.db.commit()
        for sql in ("UPDATE dialogue_conservative_charges SET budget_charge_usd='0' WHERE request_id=(SELECT MIN(request_id) FROM dialogue_conservative_charges)",
                    "DELETE FROM dialogue_conservative_charges WHERE request_id=(SELECT MIN(request_id) FROM dialogue_conservative_charges)"):
            with self.subTest(sql=sql):
                self.db.execute('SAVEPOINT bad');self.db.execute(sql)
                with self.assertRaises(c.ConservativeDialogueBlocked):c.validated_rows(self.db)
                self.db.execute('ROLLBACK TO bad');self.db.execute('RELEASE bad')
        self.db.execute('SAVEPOINT raw')
        self.db.execute("UPDATE calls SET actual_cost_usd='0' WHERE request_id=?",(c.scope()['rows'][0][5],))
        with self.assertRaisesRegex(c.ConservativeDialogueBlocked,'RAW_CHANGED'):c.validated_rows(self.db)
        self.db.execute('ROLLBACK TO raw');self.db.execute('RELEASE raw')

    def test_rollback_does_not_release_hold_and_next_day_keeps_liability(self):
        self.db.execute('BEGIN IMMEDIATE');add_audit(self.db);self.db.rollback()
        self.assertEqual(Decimal(self.summary()['unresolved_reserved_usd']),Decimal('0.028'))
        add_audit(self.db);self.db.commit();self.now+=timedelta(days=1)
        after=self.summary()
        self.assertEqual(Decimal(after['total_conservative_charged_usd']),Decimal('0.042'))
        self.assertEqual(Decimal(after['conservative_charged_usd']),Decimal(0))
        self.assertEqual(Decimal(after['unverified_key_liability_usd']),Decimal('0.042'))

    def test_fresh_key_limit_includes_old_and_new_conservative_liability(self):
        add_audit(self.db)
        self.db.execute('CREATE TABLE fixture_identity(label TEXT PRIMARY KEY)')
        self.db.execute('INSERT INTO fixture_identity VALUES(?)',(LABEL,));self.db.commit()
        budget=DailyBudget(self.path,clock=lambda:self.now)
        specs=[CallSpec('extraction',synthetic_bound='0.014'),CallSpec('verifier',synthetic_bound='0.016')]
        with self.assertRaises(BudgetBlocked):budget.reserve(specs,key_remaining='0.071')
        branch,_=budget.reserve(specs,key_remaining='0.072')
        self.assertEqual(Decimal(budget.summary()['branch_reserved_usd']),Decimal('0.030'))
        budget.release(branch)


if __name__=='__main__':unittest.main()
