"""Persistent, conservative guard for the user-approved development batch.

Only metadata is stored. An unresolved call blocks further dispatch, including
after restart. Either a provider key cap or a verified whole-context cost bound
is required before dispatch; ordinary web traffic is never enabled here.
This module does not create clients, send requests or enable ordinary web traffic.
"""
from contextlib import contextmanager
from decimal import Decimal, InvalidOperation
from pathlib import Path
import sqlite3
from uuid import uuid4
from datetime import datetime, timezone
import hashlib
import json

MODEL = 'qwen/qwen3.8-27b'
MAX_REQUESTS = 20
BUDGET = Decimal('0.10')
ENDPOINT = 'near-ai/fp8'
CONTEXT_CEILING = 262144
OUTPUT_CEILING = 600
PROMPT_PRICE_CEILING = Decimal('0.00000004')
COMPLETION_PRICE_CEILING = Decimal('0.00000135')
APPROVED_429_CLAIM = '9ec343e3-ca8d-4a61-af73-61a151cba4b0'
APPROVAL_429_SHA = '8aae27fc808845931ebc4ea6ab471c35c01d71360d78f8c7554b1f74753c7ca8'
REVIEW_429_SHA = '612be5a004ecda6ea7a78965d06af8f6c55597b62502fe10062309afd4bcc77f'


class BudgetBlocked(RuntimeError):
    """Safe reason code only; never include provider payload or credentials."""


def amount(value):
    if value is None or isinstance(value, bool):
        raise BudgetBlocked('BUDGET_AMOUNT_MISSING')
    try:
        number = Decimal(str(value))
    except InvalidOperation:
        raise BudgetBlocked('BUDGET_AMOUNT_INVALID') from None
    if not number.is_finite() or number < 0:
        raise BudgetBlocked('BUDGET_AMOUNT_INVALID')
    return number


def key_remaining(metadata):
    if 'limit_reset' not in metadata or metadata['limit_reset'] is not None:
        raise BudgetBlocked('KEY_RESET_NOT_ALLOWED')
    limit = amount(metadata.get('limit'))
    remaining = amount(metadata.get('limit_remaining'))
    if not Decimal(0) < limit <= BUDGET or not Decimal(0) < remaining <= limit:
        raise BudgetBlocked('KEY_SPENDING_LIMIT_NOT_READY')
    if metadata.get('is_management_key') or metadata.get('is_provisioning_key'):
        raise BudgetBlocked('INFERENCE_KEY_REQUIRED')
    return remaining


def bounded_endpoint_cost(metadata):
    """Reserve the whole endpoint context, not an estimated prompt token count.

Caller must freshly GET endpoint metadata and send the returned routing guard.
Unknown billing components or a changed endpoint fail closed.
"""
    if metadata.get('id') != MODEL:
        raise BudgetBlocked('ENDPOINT_MODEL_CHANGED')
    matches = [e for e in metadata.get('endpoints', []) if e.get('tag') == ENDPOINT]
    if len(matches) != 1:
        raise BudgetBlocked('ENDPOINT_NOT_UNIQUE')
    endpoint = matches[0]
    context = endpoint.get('context_length')
    output = endpoint.get('max_completion_tokens')
    if endpoint.get('model_id') != MODEL or endpoint.get('status') != 0 or type(context) is not int or not 1 <= context <= CONTEXT_CEILING or type(output) is not int or output < OUTPUT_CEILING:
        raise BudgetBlocked('ENDPOINT_CONTEXT_OR_OUTPUT_CHANGED')
    if not {'max_tokens', 'reasoning', 'temperature'} <= set(endpoint.get('supported_parameters', [])):
        raise BudgetBlocked('ENDPOINT_PARAMETERS_UNSUPPORTED')
    pricing = endpoint.get('pricing', {})
    for field, value in pricing.items():
        if field not in {'prompt', 'completion', 'input_cache_read', 'discount'} and amount(value) != 0:
            raise BudgetBlocked('UNBOUNDED_BILLING_COMPONENT')
    if amount(pricing.get('prompt')) > PROMPT_PRICE_CEILING or amount(pricing.get('completion')) > COMPLETION_PRICE_CEILING or amount(pricing.get('input_cache_read', 0)) > PROMPT_PRICE_CEILING:
        raise BudgetBlocked('ENDPOINT_PRICE_CHANGED')
    # Also reserve 5% and round upward to a cent fragment; never rely on discount.
    upper = (Decimal(context) * PROMPT_PRICE_CEILING + Decimal(OUTPUT_CEILING) * COMPLETION_PRICE_CEILING) * Decimal('1.05')
    return upper.quantize(Decimal('0.001'), rounding='ROUND_CEILING')


def bounded_key_remaining(metadata):
    limit = amount(metadata.get('limit'))
    remaining = amount(metadata.get('limit_remaining'))
    if not Decimal(0) < remaining <= limit or metadata.get('is_management_key') or metadata.get('is_provisioning_key'):
        raise BudgetBlocked('KEY_QUOTA_NOT_READY')
    return remaining


class DevelopmentBudget:
    def __init__(self, path: Path, *, grant_id=None):
        self.path = Path(path)
        self.grant_id = grant_id
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with self._connect() as connection:
            connection.execute('CREATE TABLE IF NOT EXISTS policy (id INTEGER PRIMARY KEY CHECK(id=1), model TEXT NOT NULL, request_limit INTEGER NOT NULL, budget_usd TEXT NOT NULL)')
            connection.execute('CREATE TABLE IF NOT EXISTS calls (request_id TEXT PRIMARY KEY, state TEXT NOT NULL CHECK(state IN (\'CLAIMED\',\'COMPLETED\',\'UNKNOWN\')), reserved_usd TEXT NOT NULL, actual_cost_usd TEXT NULL)')
            # Accounting resolution is separate from dispatch/chat outcome.
            # Original UNKNOWN/reservation and all old claims remain untouched.
            connection.execute('CREATE TABLE IF NOT EXISTS manual_settlements (request_id TEXT PRIMARY KEY REFERENCES calls(request_id), outcome TEXT NOT NULL, model_token_cost_usd TEXT NOT NULL, original_state TEXT NOT NULL, original_reserved_usd TEXT NOT NULL, approval_sha256 TEXT NOT NULL, evidence_sha256 TEXT NOT NULL, basis TEXT NOT NULL, settled_at_utc TEXT NOT NULL)')
            connection.execute('INSERT OR IGNORE INTO policy VALUES (1,?,?,?)', (MODEL, MAX_REQUESTS, str(BUDGET)))
            if connection.execute('SELECT model,request_limit,budget_usd FROM policy WHERE id=1').fetchone() != (MODEL, MAX_REQUESTS, str(BUDGET)):
                raise BudgetBlocked('BATCH_POLICY_CHANGED')

    @contextmanager
    def _connect(self):
        connection = sqlite3.connect(self.path, timeout=5)
        try:
            connection.execute('PRAGMA busy_timeout=5000')
            connection.execute('PRAGMA foreign_keys=ON')
            with connection:
                yield connection
        finally:
            connection.close()

    def reserve(self, metadata, endpoint_metadata=None):
        # Both metadata payloads must be freshly read before every dispatch.
        bound = bounded_endpoint_cost(endpoint_metadata) if endpoint_metadata is not None else None
        remaining = bounded_key_remaining(metadata) if bound is not None else key_remaining(metadata)
        with self._connect() as connection:
            connection.execute('BEGIN IMMEDIATE')
            if connection.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='standing_policy'").fetchone() and connection.execute('SELECT 1 FROM standing_policy WHERE id=1').fetchone():
                raise BudgetBlocked('STANDING_POLICY_REQUIRED_NO_LEGACY_SPEND')
            records = self._accounting_records(connection)
            if any(state not in ('COMPLETED', 'FAILED_PROVIDER_429') for state, _ in records):
                raise BudgetBlocked('UNRESOLVED_CALL_BLOCKS_BATCH')
            from .m7_budget_scope import scope
            grant = scope(connection, self.grant_id, records)
            if grant and grant['expired']:
                raise BudgetBlocked('M7_SESSION_EXPIRED')
            count = grant['claims'] if grant else len(records)
            limit = grant['max_requests'] if grant else MAX_REQUESTS
            if count >= limit:
                raise BudgetBlocked('REQUEST_LIMIT_REACHED')
            spent = amount(grant['actual_reported_usd']) if grant else sum((amount(cost) for _, cost in records), Decimal(0))
            ceiling = amount(grant['budget_usd']) if grant else BUDGET
            capacity = min(ceiling - spent, remaining)
            if capacity <= 0 or (bound is not None and capacity < bound):
                raise BudgetBlocked('BATCH_BUDGET_EXHAUSTED')
            request_id = str(uuid4())
            # Reserve all remaining capacity: at most one request in flight.
            # Unknown billing/outcome can never release it automatically.
            connection.execute('INSERT INTO calls VALUES (?,\'CLAIMED\',?,NULL)', (request_id, str(bound if bound is not None else capacity)))
            if grant:
                connection.execute('INSERT INTO m7_calls VALUES (?,?)', (request_id, self.grant_id))
            return request_id

    def complete(self, request_id, actual_cost):
        cost = amount(actual_cost)
        with self._connect() as connection:
            connection.execute('BEGIN IMMEDIATE')
            row = connection.execute('SELECT state,reserved_usd FROM calls WHERE request_id=?', (request_id,)).fetchone()
            if row is None or row[0] != 'CLAIMED':
                raise BudgetBlocked('CALL_NOT_PENDING')
            if cost > amount(row[1]):
                connection.execute('UPDATE calls SET state=\'UNKNOWN\',actual_cost_usd=? WHERE request_id=?', (str(cost), request_id))
                connection.commit()
                raise BudgetBlocked('REPORTED_COST_EXCEEDS_RESERVATION')
            connection.execute('UPDATE calls SET state=\'COMPLETED\',actual_cost_usd=? WHERE request_id=?', (str(cost), request_id))

    def unknown(self, request_id):
        with self._connect() as connection:
            connection.execute('UPDATE calls SET state=\'UNKNOWN\' WHERE request_id=? AND state=\'CLAIMED\'', (request_id,))

    @staticmethod
    def _accounting_records(connection):
        rows = connection.execute('SELECT c.request_id,c.state,c.reserved_usd,c.actual_cost_usd,s.outcome,s.model_token_cost_usd,s.original_state,s.original_reserved_usd,s.approval_sha256,s.evidence_sha256,s.basis FROM calls c LEFT JOIN manual_settlements s ON s.request_id=c.request_id ORDER BY c.rowid').fetchall()
        records = []
        for claim, state, reserve, cost, outcome, settled, oldstate, oldreserve, approval, evidence, basis in rows:
            if outcome is not None:
                if (claim, state, reserve, cost, outcome, settled, oldstate, oldreserve, approval, evidence, basis) != (
                        APPROVED_429_CLAIM, 'UNKNOWN', '0.012', None, 'FAILED_PROVIDER_429', '0',
                        'UNKNOWN', '0.012', APPROVAL_429_SHA, REVIEW_429_SHA, 'MANUAL_CORRELATION_POLICY_NOT_API_BILLING'):
                    raise BudgetBlocked('SETTLEMENT_AUDIT_INVALID')
                records.append((outcome, settled))
            else:
                records.append((state, cost))
        return records

    def reconcile_approved_429(self, request_id, approval_path, evidence_path):
        """Apply only the exact user-approved historical manual resolution.

        No generic UNKNOWN release API, provider replay, or successful-chat
        fiction. Hashes pin the reviewed authorization, including its limits.
        """
        if request_id != APPROVED_429_CLAIM:
            raise BudgetBlocked('SETTLEMENT_CLAIM_NOT_APPROVED')
        try:
            approval_bytes = Path(approval_path).read_bytes()
            evidence_bytes = Path(evidence_path).read_bytes()
            if (hashlib.sha256(approval_bytes).hexdigest(), hashlib.sha256(evidence_bytes).hexdigest()) != (APPROVAL_429_SHA, REVIEW_429_SHA):
                raise BudgetBlocked('SETTLEMENT_EVIDENCE_CHANGED')
            approval = json.loads(approval_bytes)
            evidence = json.loads(evidence_bytes)
            if (approval['user_approved'] is not True or approval['local_claim_id'] != request_id or
                    approval['approved_outcome'] != 'FAILED_PROVIDER_429' or approval['approved_model_token_cost_usd'] != '0' or
                    evidence['local_unknown_claim_id'] != request_id or evidence['failed_request']['http_status'] != 429):
                raise BudgetBlocked('SETTLEMENT_EVIDENCE_NOT_APPROVED')
        except BudgetBlocked:
            raise
        except Exception:
            raise BudgetBlocked('SETTLEMENT_EVIDENCE_UNAVAILABLE') from None
        with self._connect() as connection:
            connection.execute('BEGIN IMMEDIATE')
            self._accounting_records(connection)  # Validate retained audit before replay.
            old = connection.execute('SELECT state,reserved_usd,actual_cost_usd FROM calls WHERE request_id=?', (request_id,)).fetchone()
            if old != ('UNKNOWN', '0.012', None):
                raise BudgetBlocked('SETTLEMENT_STALE_CALL_STATE')
            if connection.execute('SELECT 1 FROM manual_settlements WHERE request_id=?', (request_id,)).fetchone():
                return 'ALREADY_SETTLED_FAILED_PROVIDER_429'
            connection.execute('INSERT INTO manual_settlements VALUES (?,?,?,?,?,?,?,?,?)',
                               (request_id, 'FAILED_PROVIDER_429', '0', old[0], old[1],
                                APPROVAL_429_SHA, REVIEW_429_SHA, 'MANUAL_CORRELATION_POLICY_NOT_API_BILLING',
                                datetime.now(timezone.utc).isoformat()))
            return 'SETTLED_FAILED_PROVIDER_429'

    def summary(self):
        with self._connect() as connection:
            records = self._accounting_records(connection)
            raw = connection.execute('SELECT state,reserved_usd FROM calls ORDER BY rowid').fetchall()
            from .m7_budget_scope import scope
            grant = scope(connection, self.grant_id, records) if self.grant_id is not None else None
        result = {'claims': len(records), 'max_requests': MAX_REQUESTS, 'budget_usd': str(BUDGET),
                'actual_reported_usd': str(sum((amount(cost) for _, cost in records if cost is not None), Decimal(0))),
                'completed': sum(state == 'COMPLETED' for state, _ in records),
                'failed_reconciled': sum(state == 'FAILED_PROVIDER_429' for state, _ in records),
                'raw_unknown': sum(state == 'UNKNOWN' for state, _ in raw),
                'unresolved_reserved_usd': str(sum((amount(reserve) for (state, reserve), (effective, _) in zip(raw, records) if effective not in ('COMPLETED', 'FAILED_PROVIDER_429')), Decimal(0))),
                'unresolved': sum(state not in ('COMPLETED', 'FAILED_PROVIDER_429') for state, _ in records)}
        if grant:
            result.update(total_claims=result['claims'], total_actual_reported_usd=result['actual_reported_usd'],
                          total_completed=result['completed'],total_failed_reconciled=result['failed_reconciled'],
                          total_raw_unknown=result['raw_unknown'])
            result.update(grant)
        return result
