"""Offline contracts for paid04's proposed conservative budget accounting."""
from contextlib import closing
from datetime import datetime, timezone
from decimal import Decimal
import sqlite3
import tempfile
from pathlib import Path
import unittest
import importlib.util

from aiu04.shared_accounting import create_fixture
from aiu06.legacy_standing_budget import StandingBudget as LegacyReader
from src.standing_budget import StandingBudget as InstalledReader
from aiu06 import conservative_accounting_candidate as c

NOW = datetime(2026, 10, 30, 13, tzinfo=timezone.utc)


class ConservativeCandidateTests(unittest.TestCase):
    def setUp(self):
        c.FIXTURE_ROOT.mkdir(parents=True, exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(dir=c.FIXTURE_ROOT)
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / 'fixture.sqlite'
        self.shared = create_fixture(self.path, lambda: NOW)
        self.db = sqlite3.connect(self.path)
        self.addCleanup(self.db.close)
        self.db.execute('PRAGMA foreign_keys=ON')
        self.db.execute('CREATE TABLE conservative_fixture(label TEXT PRIMARY KEY)')
        self.db.execute('INSERT INTO conservative_fixture VALUES(?)', (c.FIXTURE_LABEL,))
        self.db.execute("INSERT INTO calls VALUES(?,'UNKNOWN','0.014',NULL)", (c.CALL,))
        self.db.execute('INSERT INTO standing_calls VALUES(?,?,?,?,NULL)',
                        (c.CALL, c.POLICY, '2026-10-30T09:12:39.768712+00:00', c.DAY))
        self.db.execute('INSERT INTO aiu04_reservations VALUES(?,?,?,?,?,?,?)',
                        (c.RESERVATION, c.BRANCH, 'extraction', '0.014', 'DISPATCHED', c.CALL, c.DAY))
        self.db.commit()

    def base(self, reader=InstalledReader, now=NOW):
        obj = object.__new__(reader)
        obj.clock = lambda: now
        return obj._summary(self.db)

    def snapshot(self):
        return {t: self.db.execute('SELECT * FROM "' + t + '" ORDER BY rowid').fetchall()
                for (t,) in self.db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name!=?", (c.TABLE,))}

    def test_absent_table_preserves_existing_readers_and_raw_unknown(self):
        for reader in (InstalledReader, LegacyReader):
            base = self.base(reader)
            self.assertEqual(c.project_summary(self.db, base), base)
            self.assertEqual(base['unresolved_reserved_usd'], '0.014')

    def test_resolution_is_idempotent_and_preserves_all_original_rows(self):
        old = self.snapshot()
        self.assertEqual(c.add_fixture_charge(self.db), 'ADDED_TO_FIXTURE_ONLY')
        self.assertEqual(c.add_fixture_charge(self.db), 'ALREADY_PRESENT')
        self.assertEqual(self.snapshot(), old)
        self.assertEqual(self.db.execute('SELECT count(*) FROM ' + c.TABLE).fetchone(), (1,))

    def test_same_day_budget_available_does_not_increase_or_double_charge(self):
        base = self.base()
        c.add_fixture_charge(self.db)
        new = c.project_summary(self.db, base)
        self.assertEqual(new['available_usd'], base['available_usd'])
        self.assertEqual(new['actual_reported_usd'], '0')
        self.assertEqual(new['total_actual_reported_usd'], '0')
        self.assertEqual(new['total_conservative_charged_usd'], '0.014')
        self.assertEqual(new['unresolved'], 0)
        self.assertEqual(new['raw_unknown_calls'], 1)
        self.assertEqual(new['claims'], base['claims'])
        self.assertEqual(c.key_liability(new), Decimal('0.014'))

    def test_both_installed_and_legacy_reader_contracts_match_shared(self):
        c.add_fixture_charge(self.db)
        expected = c.project_summary(self.db, self.base())
        self.assertEqual(c.project_summary(self.db, self.base(LegacyReader)), expected)
        projected = c.project_summary(self.db, self.shared.summary())
        for k, v in expected.items():
            self.assertEqual(projected[k], v, k)

    def test_next_day_consumes_lifetime_and_preserves_key_liability(self):
        c.add_fixture_charge(self.db)
        next_day = datetime(2026, 10, 31, 1, tzinfo=timezone.utc)
        base = self.base(now=next_day)
        new = c.project_summary(self.db, base)
        self.assertEqual(new['conservative_charged_usd'], '0')
        self.assertEqual(new['total_conservative_charged_usd'], '0.014')
        self.assertEqual(new['total_claims'], 1)
        self.assertEqual(c.key_liability(new), Decimal('0.014'))
        self.assertLessEqual(Decimal(new['available_usd']), Decimal(base['available_usd']) + c.BOUND)

    def test_lifetime_cap_cannot_be_replenished_by_day_change(self):
        self.db.execute("INSERT INTO calls VALUES('completed','COMPLETED','1.980','1.980')")
        self.db.execute("INSERT INTO standing_calls VALUES('completed',?,?,?,NULL)",
                        (c.POLICY, '2026-10-29T09:00:00+00:00', '2026-10-29'))
        self.db.commit()
        c.add_fixture_charge(self.db)
        new = c.project_summary(self.db, self.base(now=datetime(2026, 11, 1, tzinfo=timezone.utc)))
        self.assertEqual(Decimal(new['available_usd']), Decimal('0.006'))
        self.assertEqual(new['total_actual_reported_usd'], '1.980')

    def test_unrelated_unknown_still_blocks_and_reserves_full_amount(self):
        self.db.execute("INSERT INTO calls VALUES('other','UNKNOWN','0.020',NULL)")
        self.db.execute("INSERT INTO standing_calls VALUES('other',?,?,?,NULL)", (c.POLICY, NOW.isoformat(), c.DAY))
        self.db.commit()
        c.add_fixture_charge(self.db)
        new = c.project_summary(self.db, self.base())
        self.assertEqual(new['unresolved'], 1)
        self.assertEqual(Decimal(new['unresolved_reserved_usd']), Decimal('0.020'))
        self.assertEqual(c.key_liability(new), Decimal('0.034'))

    def test_raw_identity_state_bound_or_observation_change_fails_closed(self):
        c.add_fixture_charge(self.db)
        for sql in ("UPDATE calls SET state='COMPLETED',actual_cost_usd='0' WHERE request_id=?",
                    "UPDATE calls SET reserved_usd='0.013' WHERE request_id=?",
                    "UPDATE standing_calls SET observation_json='{}' WHERE request_id=?"):
            self.db.execute('SAVEPOINT mutate')
            self.db.execute(sql, (c.CALL,))
            with self.assertRaisesRegex(c.CandidateBlocked, 'EXACT_RAW_CLAIM_CHANGED'):
                c.validated_charge(self.db)
            self.db.execute('ROLLBACK TO mutate');self.db.execute('RELEASE mutate')

    def test_audit_tamper_unknown_claim_or_second_resolution_fails_closed(self):
        c.add_fixture_charge(self.db)
        for column, value in (('budget_charge_usd', '0'), ('request_id', 'other'),
                              ('design_approval_sha256', 'wrong'), ('evidence_sha256', 'wrong'),
                              ('basis', 'ACTUAL_BILLING'), ('generation_id', 'other')):
            self.db.execute('SAVEPOINT mutate')
            if column == 'request_id':
                self.db.execute("INSERT INTO calls VALUES('other','UNKNOWN','0.014',NULL)")
            self.db.execute('UPDATE ' + c.TABLE + ' SET ' + column + '=?', (value,))
            with self.assertRaisesRegex(c.CandidateBlocked, 'CONSERVATIVE_AUDIT_INVALID'):
                c.validated_charge(self.db)
            self.db.execute('ROLLBACK TO mutate');self.db.execute('RELEASE mutate')

    def test_deleted_resolution_restores_raw_block_not_free_budget(self):
        base = self.base()
        c.add_fixture_charge(self.db)
        self.db.execute('DELETE FROM ' + c.TABLE);self.db.commit()
        self.assertEqual(c.project_summary(self.db, base), base)
        self.assertFalse(c.exact_baseline_exception(self.db, c.RESERVATION))

    def test_exact_baseline_exception_never_applies_to_other_turn(self):
        c.add_fixture_charge(self.db)
        self.assertTrue(c.exact_baseline_exception(self.db, c.RESERVATION))
        self.assertFalse(c.exact_baseline_exception(self.db, 'other'))

    def test_failed_insert_rolls_back_without_changing_original_rows(self):
        self.db.execute(c.DDL)
        self.db.execute("CREATE TRIGGER reject_charge BEFORE INSERT ON " + c.TABLE + " BEGIN SELECT RAISE(ABORT,'fixture'); END")
        self.db.commit()
        old = self.snapshot()
        with self.assertRaises(sqlite3.IntegrityError):
            c.add_fixture_charge(self.db)
        self.assertFalse(self.db.in_transaction)
        self.assertEqual(self.snapshot(), old)
        self.assertEqual(c.validated_charge(self.db), 0)

    def test_fixture_writer_refuses_unmarked_database(self):
        self.db.execute('DROP TABLE conservative_fixture');self.db.commit()
        with self.assertRaisesRegex(c.CandidateBlocked, 'FIXTURE_MARKER_REQUIRED'):
            c.add_fixture_charge(self.db)

    def test_stricter_existing_reader_deduction_is_preserved(self):
        base = self.base();base['available_usd'] = '0.100'
        c.add_fixture_charge(self.db)
        self.assertEqual(c.project_summary(self.db, base)['available_usd'], '0.100')

    def test_projected_summary_cannot_be_projected_twice(self):
        c.add_fixture_charge(self.db)
        new = c.project_summary(self.db, self.base())
        with self.assertRaisesRegex(c.CandidateBlocked, 'SUMMARY_RAW_LIABILITY_MISMATCH'):
            c.project_summary(self.db, new)

    def operator(self):
        path = Path(__file__).resolve().parents[2].parent / 'thesis-hub/scripts/aiu06_conservative_apply.py'
        spec = importlib.util.spec_from_file_location('conservative_operator_fixture', path)
        obj = importlib.util.module_from_spec(spec);spec.loader.exec_module(obj)
        return obj

    def test_application_operator_rejects_design_only_or_wrong_packet_approval(self):
        operator = self.operator()
        valid = dict(approved=True, scope='AIU06_PAID04_EXACT_CONSERVATIVE_APPLY',
                     packet_sha256='a' * 64, budget_charge_usd='0.014', call_id=c.CALL,
                     preserve_raw_unknown=True, actual_cost_remains_unknown=True,
                     inference_posts=0, demo_restart=False)
        operator.validate_approval(valid, 'a' * 64)
        for field, value in (('approved', 1), ('scope', 'AIU06_PAID04_CONSERVATIVE_ACCOUNTING_DESIGN'),
                             ('budget_charge_usd', '0'), ('packet_sha256', 'b' * 64),
                             ('inference_posts', 1), ('demo_restart', True)):
            changed = dict(valid);changed[field] = value
            with self.assertRaisesRegex(RuntimeError, 'EXACT_APPLICATION_APPROVAL_REQUIRED'):
                operator.validate_approval(changed, 'a' * 64)
        self.assertEqual(c.validated_charge(self.db), 0)

    def test_application_insert_is_transactional_and_only_adds_exact_audit(self):
        operator = self.operator();old = self.snapshot()
        with self.assertRaisesRegex(RuntimeError, 'APPLICATION_TRANSACTION_REQUIRED'):
            operator.insert_exact_audit(self.db, c)
        self.db.execute('BEGIN IMMEDIATE')
        operator.insert_exact_audit(self.db, c)
        self.assertEqual(c.validated_charge(self.db), c.BOUND)
        self.db.rollback()
        self.assertEqual(c.validated_charge(self.db), 0)
        self.assertEqual(self.snapshot(), old)
        self.db.execute('BEGIN IMMEDIATE')
        operator.insert_exact_audit(self.db, c);self.db.commit()
        self.assertEqual(self.snapshot(), old)
        self.assertEqual(c.validated_charge(self.db), c.BOUND)


if __name__ == '__main__':
    unittest.main()
