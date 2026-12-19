from datetime import datetime, timedelta, timezone
from decimal import Decimal
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import httpx

from aiu04.guard import CallSpec, GuardedTurn, GuardError, ScriptedClient
from aiu04.provider import OpenRouterClient
from aiu04.shared_accounting import ROOT, create_fixture
from continuous_demo.budget import DailyBudget, prepare_schema
from src.development_budget import BudgetBlocked


class DailyBudgetTest(unittest.TestCase):
    def setUp(self):
        ROOT.mkdir(parents=True, exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(dir=ROOT)
        self.addCleanup(self.temp.cleanup)
        self.now = datetime(2026, 11, 6, 16, 59, tzinfo=timezone.utc)
        self.path = Path(self.temp.name)/"ledger.sqlite"
        create_fixture(self.path, lambda: self.now)
        prepare_schema(self.path)
        self.budget = DailyBudget(self.path, clock=lambda: self.now)
        self.specs = [CallSpec("extraction", synthetic_bound="0.014"),
                      CallSpec("verifier", synthetic_bound="0.016")]

    def reserve(self):
        branch, ids = self.budget.reserve(self.specs, key_remaining="10")
        with self.budget.legacy._connect() as db:
            db.executemany("INSERT INTO continuous_reservations VALUES(?)", [(rid,) for rid in ids.values()])
        return branch, ids

    def test_two_hundred_calls_reset_at_vietnam_midnight_and_restart_keeps_holds(self):
        for _ in range(100):
            branch, ids = self.reserve()
            for rid in ids.values():
                self.budget.dispatch(rid)
                self.budget.settle(rid, "0.005")
        self.assertEqual(self.budget.local_admission()["code"], "STANDING_DAILY_CALL_LIMIT")
        with self.assertRaises(BudgetBlocked):
            self.reserve()
        self.now += timedelta(minutes=1)
        reopened = DailyBudget(self.path, clock=lambda: self.now)
        self.assertEqual(reopened.summary()["claims"], 0)
        self.assertTrue(reopened.local_admission()["available"])
        branch, ids = self.reserve()
        reopened = DailyBudget(self.path, clock=lambda: self.now)
        self.assertEqual(reopened.summary()["claims"], 2)
        self.assertEqual(reopened.summary()["branch_reserved_usd"], "0.030")

    def test_insufficient_key_and_unsafe_accounting_remain_blocked(self):
        with self.assertRaises(BudgetBlocked):
            self.budget.reserve(self.specs, key_remaining="0.001")
        with self.budget.legacy._connect() as db:
            db.execute("UPDATE standing_control SET unsafe_cost=1 WHERE id=1")
        self.assertEqual(self.budget.local_admission()["code"], "ACCOUNTING_UNSAFE")

    def test_guard_accepts_concrete_daily_budget_with_shared_admission(self):
        def unexpected_request(request):
            self.fail(f"Unexpected provider HTTP: {request.method}")

        client = OpenRouterClient(transport=httpx.MockTransport(unexpected_request))
        self.addCleanup(client.http.close)
        bounds = {"extraction": Decimal("0.014"), "verifier": Decimal("0.016")}
        with patch.object(client, "admission", return_value=dict(bounds=bounds, key_remaining="10")) as admission:
            turn = GuardedTurn(self.budget, client, self.specs, deadline=10,
                               before_dispatch=lambda: None, clock=lambda: 0)
            self.addCleanup(turn.close)
            admission.assert_called_once_with(timeout=10)
            self.assertEqual(self.budget.summary()["branch_reserved_usd"], "0.030")
            turn.close()
            self.assertEqual(self.budget.summary()["branch_reserved_usd"], "0")

    def test_guard_keeps_exact_type_and_provider_checks(self):
        class OtherBudget(DailyBudget):
            pass

        other = OtherBudget(self.path, clock=lambda: self.now)
        with self.assertRaisesRegex(GuardError, "D3B_LIVE_NOT_APPROVED"):
            GuardedTurn(other, ScriptedClient([]), self.specs, deadline=10,
                        before_dispatch=lambda: None, clock=lambda: 0)
        with self.assertRaisesRegex(GuardError, "SHARED_PROVIDER_METADATA_REQUIRED"):
            GuardedTurn(self.budget, ScriptedClient([]), self.specs, deadline=10,
                        before_dispatch=lambda: None, clock=lambda: 0)
