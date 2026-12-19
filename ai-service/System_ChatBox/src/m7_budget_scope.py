"""One bounded M7 grant in the existing audit ledger; never reset old policy."""
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import hashlib
import json
from pathlib import Path

from .development_budget import BudgetBlocked, amount

GRANT = 'M7-2026-10-17'


def initialize(connection):
    connection.execute('CREATE TABLE IF NOT EXISTS m7_grant (id INTEGER PRIMARY KEY CHECK(id=1), name TEXT NOT NULL UNIQUE, approval_sha256 TEXT NOT NULL, started_at_utc TEXT NOT NULL, expires_at_utc TEXT NOT NULL, max_requests INTEGER NOT NULL, budget_usd TEXT NOT NULL)')
    connection.execute('CREATE TABLE IF NOT EXISTS m7_calls (request_id TEXT PRIMARY KEY REFERENCES calls(request_id), grant_name TEXT NOT NULL REFERENCES m7_grant(name))')


def activate(budget, approval_path, *, now=None):
    body = Path(approval_path).read_bytes()
    approval = json.loads(body)
    if (approval.get('approved') is not True or approval.get('answer') != 'Duyệt gói 24 HTTP / 0,30 USD và effects trên' or
            (approval.get('max_inference_http'), approval.get('budget_usd'), approval.get('session_minutes'), approval.get('max_web_turns'), approval.get('max_conversations')) != (24, '0.30', 180, 12, 4)):
        raise BudgetBlocked('M7_APPROVAL_INVALID')
    digest = hashlib.sha256(body).hexdigest()
    now = now or datetime.now(timezone.utc)
    with budget._connect() as connection:
        connection.execute('BEGIN IMMEDIATE')
        initialize(connection)
        row = connection.execute('SELECT name,approval_sha256,started_at_utc,expires_at_utc,max_requests,budget_usd FROM m7_grant WHERE id=1').fetchone()
        if row:
            if row[0] != GRANT or row[1] != digest or row[4:] != (24, '0.30'):
                raise BudgetBlocked('M7_GRANT_CONFLICT_NO_RENEWAL')
            return row
        records = budget._accounting_records(connection)
        if any(state not in ('COMPLETED', 'FAILED_PROVIDER_429') for state, _ in records):
            raise BudgetBlocked('UNRESOLVED_CALL_BLOCKS_BATCH')
        row = (GRANT, digest, now.isoformat(), (now + timedelta(minutes=180)).isoformat(), 24, '0.30')
        connection.execute('INSERT INTO m7_grant VALUES (1,?,?,?,?,?,?)', row)
        return row


def scope(connection, grant_id, all_records, *, now=None):
    # Old development clients cannot spend the remaining historical batch
    # beside M7. After activation every dispatch must name this shared grant.
    tables = connection.execute("SELECT name FROM sqlite_master WHERE type='table' AND name='m7_grant'").fetchone()
    row = connection.execute('SELECT name,expires_at_utc,max_requests,budget_usd FROM m7_grant WHERE id=1').fetchone() if tables else None
    if not row:
        if grant_id is not None:
            raise BudgetBlocked('M7_GRANT_NOT_ACTIVATED')
        return None
    if grant_id != row[0]:
        raise BudgetBlocked('M7_SHARED_GRANT_REQUIRED')
    expiry = datetime.fromisoformat(row[1])
    if expiry.tzinfo is None or (row[2], row[3]) != (24, '0.30'):
        raise BudgetBlocked('M7_GRANT_INVALID')
    rows = connection.execute('SELECT c.state,c.actual_cost_usd FROM calls c JOIN m7_calls m ON m.request_id=c.request_id WHERE m.grant_name=?', (grant_id,)).fetchall()
    return dict(claims=len(rows), max_requests=row[2], budget_usd=row[3],
                actual_reported_usd=str(sum((amount(cost) for _, cost in rows if cost is not None), Decimal(0))),
                completed=sum(state == 'COMPLETED' for state, _ in rows),
                raw_unknown=sum(state == 'UNKNOWN' for state, _ in rows),failed_reconciled=0,
                expires_at_utc=row[1], expired=(now or datetime.now(timezone.utc)) >= expiry)
