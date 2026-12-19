"""Offline policy boundaries; no real approval, DB, model or HTTP access."""
from dataclasses import replace
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import hashlib
import unittest

from aiu04.guard import GuardError
from aiu07.session_policy import (
    OwnerPin, PublicationPin, SessionWindow, check_capacity, validate_policy,
    WINDOW_SECONDS, MAX_PAID_TURNS, MAX_POSTS, MAX_USD, MAX_METADATA_GETS,
    PUBLICATION_MODE,
)


class SessionPolicyTests(unittest.TestCase):
    def setUp(self):
        self.now = datetime(2026, 10, 31, tzinfo=timezone.utc)
        self.policy = dict(schema='aiu07-session-policy-v1', window_seconds=1800,
                           max_paid_turns=3, max_posts=6, max_usd='0.09',
                           max_metadata_gets=20, publication_mode=PUBLICATION_MODE,
                           auto_renew=False)
        self.pin = PublicationPin('00000000-0000-0000-0000-000000000001', 40, 80,
                                  'a' * 64, 'b' * 64,
                                  '00000000-0000-0000-0000-000000000002',
                                  self.now + timedelta(days=1))

    def capacity(self, **changes):
        args = dict(paid_turns=1, posts=0, liability_usd=Decimal(0),
                    phases=('extraction', 'verifier'))
        check_capacity(**dict(args, **changes))

    def test_selected_limits_and_exact_schema(self):
        validate_policy(self.policy)
        self.assertEqual((WINDOW_SECONDS, MAX_PAID_TURNS, MAX_POSTS, MAX_USD,
                          MAX_METADATA_GETS), (1800, 3, 6, Decimal('.09'), 20))
        for change in (dict(auto_renew=True), dict(window_seconds=3600),
                       dict(max_paid_turns=4), dict(max_posts=7), dict(max_usd='0.10'),
                       dict(max_metadata_gets=21), dict(window_seconds=1800.0),
                       dict(max_paid_turns=True), dict(schema='aiu06-paid-grant-v2-serial'),
                       dict(publication_mode='AUTO_PUBLISH'), dict(extra_permission=True)):
            with self.subTest(change=change), self.assertRaises(GuardError):
                validate_policy(dict(self.policy, **change))
        with self.assertRaises(GuardError):
            validate_policy({k: v for k, v in self.policy.items() if k != 'auto_renew'})

    def test_three_full_turns_exactly_fit_conservative_liability(self):
        for turn in range(1, 4):
            self.capacity(paid_turns=turn, posts=(turn - 1) * 2,
                          liability_usd=Decimal('.03') * (turn - 1))
        with self.assertRaisesRegex(GuardError, 'TURN_CAP'):
            self.capacity(paid_turns=4)

    def test_low_actual_cost_does_not_refill_turn_or_post_cap(self):
        with self.assertRaisesRegex(GuardError, 'POST_CAP'):
            self.capacity(paid_turns=3, posts=5)
        with self.assertRaisesRegex(GuardError, 'POST_CAP'):
            self.capacity(posts=6, phases=('verifier',))
        with self.assertRaisesRegex(GuardError, 'TURN_CAP'):
            self.capacity(paid_turns=4, liability_usd=Decimal('.0001'))

    def test_unknown_liability_consumes_available_session_cap(self):
        self.capacity(liability_usd=Decimal('.060'))
        with self.assertRaisesRegex(GuardError, 'USD_CAP'):
            self.capacity(liability_usd=Decimal('.060000001'))
        self.capacity(posts=5, liability_usd=Decimal('.074'), phases=('verifier',))

    def test_invalid_usage_and_phase_plans_fail_closed(self):
        for change in (dict(paid_turns=True), dict(paid_turns=0), dict(posts=-1),
                       dict(posts=True), dict(liability_usd=Decimal('NaN')),
                       dict(liability_usd=Decimal('Infinity')), dict(liability_usd=Decimal('-1')),
                       dict(liability_usd=.01), dict(phases=()),
                       dict(phases=('extraction',)), dict(phases=['verifier']),
                       dict(phases=('verifier', 'verifier'))):
            with self.subTest(change=change), self.assertRaises(GuardError):
                self.capacity(**change)

    def test_window_uses_both_clocks_and_closes_at_boundary(self):
        window = SessionWindow(self.now, 100.0)
        window.check(self.now + timedelta(seconds=1799), 1899.0)
        for seconds, monotonic in ((1800, 100), (0, 1900), (-1, 100), (0, 99)):
            with self.subTest(seconds=seconds, monotonic=monotonic), self.assertRaises(GuardError):
                window.check(self.now + timedelta(seconds=seconds), monotonic)

    def test_clock_invalid_values_rejected(self):
        for clock in (True, float('nan'), float('inf'), -1):
            with self.subTest(clock=clock), self.assertRaises(GuardError):
                SessionWindow(self.now, clock)
        with self.assertRaises(GuardError):
            SessionWindow(self.now.replace(tzinfo=None), 100)
        with self.assertRaises(GuardError):
            SessionWindow(self.now, 100).check(self.now, float('nan'))

    def test_publication_pin_includes_both_revisions_proof_and_fx(self):
        self.pin.check(self.pin, self.now, self.now)
        for change in (dict(ai_revision=41), dict(web_revision=81),
                       dict(manifest_sha256='c' * 64), dict(proof_sha256='c' * 64),
                       dict(generation='00000000-0000-0000-0000-000000000003'),
                       dict(fx_snapshot_id='00000000-0000-0000-0000-000000000003'),
                       dict(fx_valid_until=self.now + timedelta(days=2))):
            with self.subTest(change=change), self.assertRaisesRegex(GuardError, 'PUBLICATION_CHANGED'):
                self.pin.check(replace(self.pin, **change), self.now, self.now)

    def test_fx_must_cover_whole_window_and_never_extend_ttl(self):
        exact = replace(self.pin, fx_valid_until=self.now + timedelta(seconds=1800))
        exact.check(exact, self.now, self.now + timedelta(seconds=1799))
        for ttl in (1799, 0, -1):
            short = replace(self.pin, fx_valid_until=self.now + timedelta(seconds=ttl))
            with self.subTest(ttl=ttl), self.assertRaisesRegex(GuardError, 'FX_EXPIRED_OR_TOO_SHORT'):
                short.check(short, self.now, self.now)
        with self.assertRaises(GuardError):
            exact.check(exact, self.now, exact.fx_valid_until)

    def test_invalid_publication_pins_rejected(self):
        for change in (dict(generation='not-a-uuid'), dict(ai_revision=True),
                       dict(web_revision=-1), dict(manifest_sha256='A' * 64),
                       dict(proof_sha256='a' * 63), dict(fx_snapshot_id=None),
                       dict(fx_valid_until=self.now.replace(tzinfo=None))):
            with self.subTest(change=change), self.assertRaises(GuardError):
                replace(self.pin, **change)

    def test_only_operator_selected_owner_and_conversation_can_pass(self):
        pin = OwnerPin(hashlib.sha256(b'fixture-owner').hexdigest(),
                       hashlib.sha256(b'fixture-sid').hexdigest(), 4)
        pin.check('fixture-owner', 'fixture-sid', 4)
        for owner, sid, revision in (('another-owner', 'fixture-sid', 4),
                                     ('fixture-owner', 'another-sid', 4),
                                     ('fixture-owner', 'fixture-sid', 5),
                                     ('fixture-owner', 'fixture-sid', True),
                                     ('', 'fixture-sid', 4), (None, 'fixture-sid', 4)):
            with self.subTest(owner=owner, sid=sid, revision=revision), self.assertRaisesRegex(
                    GuardError, 'SESSION_OWNER_NOT_SELECTED'):
                pin.check(owner, sid, revision)

    def test_owner_pin_requires_real_hashes_and_revision(self):
        for owner, sid, revision in (('*', 'b' * 64, 0), ('a' * 64, '*', 0),
                                     ('a' * 64, 'b' * 64, True), ('a' * 64, 'b' * 64, -1)):
            with self.subTest(revision=revision), self.assertRaises(GuardError):
                OwnerPin(owner, sid, revision)


if __name__ == '__main__':
    unittest.main()
