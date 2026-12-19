"""Admission adapter contract; no network, credentials, models or database."""
from decimal import Decimal
import importlib.util
from pathlib import Path
import unittest

from aiu04.provider import key_remaining
from aiu04.guard import GuardError
from aiu06.authorization import BOUNDS, amount

spec = importlib.util.spec_from_file_location(
    'aiu07_session_entry', Path(__file__).resolve().parents[2] / 'scripts/aiu07_session_serve.py')
entry = importlib.util.module_from_spec(spec)
spec.loader.exec_module(entry)


class AdmissionTests(unittest.TestCase):
    def check(self, remaining, bounds=None):
        entry.require_provider_admission(
            dict(key_remaining=remaining, bounds=BOUNDS if bounds is None else bounds), Decimal('.09'))

    def test_real_adapter_decimal_contract_accepts_exact_threshold(self):
        remaining = key_remaining(dict(limit_remaining='0.09', limit='1'))
        with self.assertRaisesRegex(GuardError, 'LIVE_AMOUNT_INVALID'):
            amount(remaining)  # Original startup failure.
        self.check(remaining)

    def test_amount_below_threshold_is_rejected(self):
        with self.assertRaisesRegex(GuardError, 'LIVE_PROVIDER_ADMISSION_CHANGED'):
            self.check(Decimal('.089999999999999999999999999'))

    def test_invalid_or_unexpected_types_are_rejected(self):
        for value in (None, True, .1, '.1', 1, Decimal('NaN'), Decimal('Infinity'), Decimal('-1')):
            with self.subTest(value=value), self.assertRaisesRegex(GuardError, 'LIVE_PROVIDER_ADMISSION_CHANGED'):
                self.check(value)

    def test_changed_provider_bounds_are_rejected(self):
        with self.assertRaisesRegex(GuardError, 'LIVE_PROVIDER_ADMISSION_CHANGED'):
            self.check(Decimal('1'), dict(extraction=Decimal('.015'), verifier=Decimal('.016')))
