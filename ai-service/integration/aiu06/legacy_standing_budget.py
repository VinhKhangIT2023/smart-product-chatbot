"""Standing demo policy B; additive accounting in the existing provider ledger.

Old calls/grants are immutable. Unknown calls retain their full bound across
midnight/restarts. Local day limits never replenish the lifetime authorization.
"""
from datetime import datetime, timedelta, timezone
from aiu06.conservative_accounting_reader import project_summary, key_liability
from decimal import Decimal
import hashlib
import json
from uuid import uuid4

from src.development_budget import (BudgetBlocked, DevelopmentBudget, amount,
                                 bounded_endpoint_cost, bounded_key_remaining)

POLICY = 'CONTINUOUS-B-2026-10-17'
VIETNAM = timezone(timedelta(hours=7))


class StandingBudget(DevelopmentBudget):
    def __init__(self, path, *, clock=None):
        super().__init__(path)
        self.clock = clock or (lambda: datetime.now(timezone.utc))
        with self._connect() as connection:
            connection.execute('CREATE TABLE IF NOT EXISTS standing_policy (id INTEGER PRIMARY KEY CHECK(id=1), name TEXT NOT NULL UNIQUE, approval_sha256 TEXT NOT NULL, activated_at_utc TEXT NOT NULL, daily_http INTEGER NOT NULL, daily_usd TEXT NOT NULL, lifetime_usd TEXT NOT NULL, failure_threshold INTEGER NOT NULL, cooldown_seconds INTEGER NOT NULL)')
            connection.execute('CREATE TABLE IF NOT EXISTS standing_calls (request_id TEXT PRIMARY KEY REFERENCES calls(request_id), policy_name TEXT NOT NULL REFERENCES standing_policy(name), started_at_utc TEXT NOT NULL, local_day TEXT NOT NULL, observation_json TEXT)')
            connection.execute('CREATE TABLE IF NOT EXISTS standing_control (id INTEGER PRIMARY KEY CHECK(id=1), failures INTEGER NOT NULL DEFAULT 0, paused_until_utc TEXT, unsafe_cost INTEGER NOT NULL DEFAULT 0)')

    def activate(self, approval_path):
        from pathlib import Path
        body = Path(approval_path).read_bytes()
        approval = json.loads(body)
        required = dict(approved=True, policy=POLICY, max_web_turns_per_day=100,
                        max_inference_http_per_day=200, daily_budget_usd='0.30',
                        lifetime_budget_usd='2.00', timezone='Asia/Ho_Chi_Minh',
                        member_turns_per_minute=5, guest_turns_per_minute=2,
                        max_output_tokens=600)
        if any(approval.get(key) != value for key, value in required.items()):
            raise BudgetBlocked('STANDING_APPROVAL_INVALID')
        threshold = approval.get('failure_threshold')
        cooldown = approval.get('cooldown_seconds')
        if (threshold, cooldown) not in ((0, 0), (3, 60)):
            raise BudgetBlocked('STANDING_CIRCUIT_NOT_APPROVED')
        digest = hashlib.sha256(body).hexdigest()
        with self._connect() as connection:
            connection.execute('BEGIN IMMEDIATE')
            old = connection.execute('SELECT name,approval_sha256 FROM standing_policy WHERE id=1').fetchone()
            if old:
                if old != (POLICY, digest):
                    raise BudgetBlocked('STANDING_POLICY_CONFLICT_NO_RENEWAL')
                return self._summary(connection)
            if any(state not in ('COMPLETED', 'FAILED_PROVIDER_429') for state, _ in self._accounting_records(connection)):
                raise BudgetBlocked('HISTORICAL_UNRESOLVED_CALLS_REQUIRE_REVIEW')
            connection.execute('INSERT INTO standing_policy VALUES(1,?,?,?,?,?,?,?,?)',
                               (POLICY, digest, self.clock().isoformat(), 200, '0.30', '2.00', threshold, cooldown))
            connection.execute('INSERT INTO standing_control(id) VALUES(1)')
            return self._summary(connection)

    def _policy(self, connection):
        row = connection.execute('SELECT name,daily_http,daily_usd,lifetime_usd,failure_threshold,cooldown_seconds FROM standing_policy WHERE id=1').fetchone()
        if row is None:
            raise BudgetBlocked('STANDING_POLICY_NOT_ACTIVATED')
        if row[:4] != (POLICY, 200, '0.30', '2.00') or row[4:] not in ((0, 0), (3, 60)):
            raise BudgetBlocked('STANDING_POLICY_INVALID')
        return row

    def _summary(self, connection):
        policy = self._policy(connection)
        now = self.clock()
        day = now.astimezone(VIETNAM).date().isoformat()
        rows = connection.execute('SELECT c.state,c.reserved_usd,c.actual_cost_usd,s.local_day FROM calls c JOIN standing_calls s ON s.request_id=c.request_id WHERE s.policy_name=?', (POLICY,)).fetchall()
        today = [row for row in rows if row[3] == day]
        # Pending from yesterday is still a liability today. Never recover it
        # by assuming that a timeout, process death, or a new day means free.
        unresolved = sum((max(amount(reserve), amount(cost) if cost is not None else Decimal(0))
                          for state, reserve, cost, _ in rows if state != 'COMPLETED'), Decimal(0))
        actual = sum((amount(cost) for state, _, cost, _ in rows if state == 'COMPLETED'), Decimal(0))
        daily = sum((amount(cost) for state, _, cost, _ in today if state == 'COMPLETED'), Decimal(0))
        control = connection.execute('SELECT failures,paused_until_utc,unsafe_cost FROM standing_control WHERE id=1').fetchone()
        if control is None:
            raise BudgetBlocked('STANDING_CONTROL_MISSING')
        paused = control[1] is not None and now < datetime.fromisoformat(control[1])
        remaining = min(amount(policy[2]) - daily - unresolved, amount(policy[3]) - actual - unresolved)
        summary = dict(policy=POLICY, local_day=day, timezone='Asia/Ho_Chi_Minh',
                    claims=len(today), max_requests=policy[1], total_claims=len(rows),
                    budget_usd=policy[2], actual_reported_usd=str(daily),
                    lifetime_budget_usd=policy[3], total_actual_reported_usd=str(actual),
                    unresolved=sum(row[0] != 'COMPLETED' for row in rows),
                    unresolved_reserved_usd=str(unresolved), available_usd=str(max(Decimal(0), remaining)),
                    paused=paused, paused_until_utc=control[1], failures=control[0],
                    unsafe_cost=bool(control[2]), expired=False)
        # AIU06-L1: same ledger/caps/settlements, including whole-branch holds.
        # A reader can be deployed before additive DDL, but staging cannot spend
        # until every caller is verified compatible and the table exists.
        self._accounting_records(connection)
        has_reservations = connection.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='aiu04_reservations'").fetchone()
        reservations = connection.execute("SELECT bound_usd,local_day FROM aiu04_reservations WHERE state='RESERVED'").fetchall() if has_reservations else []
        branch = sum((amount(bound) for bound, _ in reservations), Decimal(0))
        outside = connection.execute("SELECT c.reserved_usd,c.actual_cost_usd FROM calls c WHERE c.state!='COMPLETED' AND NOT EXISTS(SELECT 1 FROM standing_calls s WHERE s.request_id=c.request_id) AND NOT EXISTS(SELECT 1 FROM manual_settlements m WHERE m.request_id=c.request_id)").fetchall()
        historical = sum((max(amount(bound),amount(cost) if cost is not None else Decimal(0)) for bound,cost in outside), Decimal(0))
        summary.update(available_usd=str(max(Decimal(0),amount(summary['available_usd'])-branch-historical)),
                       claims=summary['claims']+sum(local_day==day for _,local_day in reservations),
                       branch_reserved_usd=str(branch), historical_outside_policy_usd=str(historical))
        return project_summary(connection, summary)

    @staticmethod
    def _admit(summary, bound, calls):
        if summary['unsafe_cost']:
            raise BudgetBlocked('STANDING_COST_BOUND_VIOLATION')
        if summary['paused']:
            raise BudgetBlocked('STANDING_PROVIDER_COOLDOWN')
        if summary['claims'] + calls > summary['max_requests']:
            raise BudgetBlocked('STANDING_DAILY_CALL_LIMIT')
        if amount(summary['available_usd']) < bound * calls:
            raise BudgetBlocked('STANDING_BUDGET_EXHAUSTED')

    def admit_turn(self, bound):
        # TargetChat serializes an entire two-call turn in this one-worker
        # deployment. reserve() below repeats the atomic money check per call.
        with self._connect() as connection:
            self._admit(self._summary(connection), amount(bound), 2)

    def reserve(self, metadata, endpoint_metadata=None):
        bound = bounded_endpoint_cost(endpoint_metadata)
        remaining = bounded_key_remaining(metadata)
        with self._connect() as connection:
            connection.execute('BEGIN IMMEDIATE')
            self._admit(self._summary(connection), bound, 1)
            # The provider key may be shared. Also deduct every unresolved
            # local liability before relying on the provider's remaining sum.
            summary = self._summary(connection)
            reserved = key_liability(summary)
            if remaining - reserved < bound:
                raise BudgetBlocked('KEY_QUOTA_NOT_READY')
            claim = str(uuid4())
            connection.execute("INSERT INTO calls VALUES(?,'CLAIMED',?,NULL)", (claim, str(bound)))
            now = self.clock()
            connection.execute('INSERT INTO standing_calls(request_id,policy_name,started_at_utc,local_day) VALUES(?,?,?,?)',
                               (claim, POLICY, now.isoformat(), now.astimezone(VIETNAM).date().isoformat()))
            return claim

    def complete(self, request_id, actual_cost):
        try:
            super().complete(request_id, actual_cost)
        except BudgetBlocked as failure:
            if str(failure) == 'REPORTED_COST_EXCEEDS_RESERVATION':
                with self._connect() as connection:
                    connection.execute('UPDATE standing_control SET unsafe_cost=1 WHERE id=1')
            raise
        with self._connect() as connection:
            connection.execute('UPDATE standing_control SET failures=0,paused_until_utc=NULL WHERE id=1')

    def unknown(self, request_id):
        with self._connect() as connection:
            connection.execute('BEGIN IMMEDIATE')
            policy = self._policy(connection)
            changed = connection.execute("UPDATE calls SET state='UNKNOWN' WHERE request_id=? AND state='CLAIMED' AND EXISTS(SELECT 1 FROM standing_calls s WHERE s.request_id=calls.request_id)", (request_id,)).rowcount
            if changed and policy[4]:
                failures = connection.execute('SELECT failures FROM standing_control WHERE id=1').fetchone()[0] + 1
                until = (self.clock() + timedelta(seconds=policy[5])).isoformat() if failures >= policy[4] else None
                connection.execute('UPDATE standing_control SET failures=?,paused_until_utc=? WHERE id=1', (failures, until))

    def observation(self, claim, safe):
        # Adapter constructs this allowlisted metadata; never store provider
        # messages, prompts, key material or arbitrary exception strings.
        allowed = {'claim_id', 'model', 'endpoint', 'prompt_tokens', 'completion_tokens',
                   'actual_cost_usd', 'state', 'generation_id', 'sent_at_utc', 'observed_at_utc',
                   'provider_http_decode_ms', 'max_tokens', 'temperature', 'error_type', 'safe_code', 'http_status'}
        if set(safe) - allowed or safe.get('claim_id') != claim:
            raise BudgetBlocked('STANDING_OBSERVATION_INVALID')
        with self._connect() as connection:
            connection.execute('UPDATE standing_calls SET observation_json=? WHERE request_id=? AND observation_json IS NULL',
                               (json.dumps(safe, ensure_ascii=True), claim))

    def summary(self):
        with self._connect() as connection:
            return self._summary(connection)
