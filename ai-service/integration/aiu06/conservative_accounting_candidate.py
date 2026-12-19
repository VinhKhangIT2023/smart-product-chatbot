"""Undeployed, exact-paid04 accounting design. Writers work on fixtures only.

This module is intentionally not imported by any runtime reader or launcher.
It does not grant live application, provider access, or permission to spend.
"""
from copy import deepcopy
from decimal import Decimal
from pathlib import Path

CALL = '3ecb16da-52a6-408e-ad14-15e039a12d3c'
RESERVATION = '80cae8c7-fadd-43dd-9bb4-a336a78e514f'
BRANCH = '04b87d19-5f6a-45d2-912a-38e0816cdbcd'
GENERATION = 'gen-1793351561-bMrXwe1A9pd6WcoWoNH0'
POLICY = 'CONTINUOUS-B-2026-10-17'
DAY = '2026-10-30'
BOUND = Decimal('0.014')
DESIGN_SHA = '2990239f892dc8db0b8a7c90baeedb774a49c8d3754bf250cb56e8103a71e34b'
EVIDENCE_SHA = 'a9c97482da5e1ad7376339439ca70a17535177ecba2658c6186e38e2a1ce6bfd'
BASIS = 'CONSERVATIVE_FULL_BOUND_NOT_PROVIDER_ACTUAL'
TABLE = 'aiu06_conservative_charges'
COLUMNS = ('request_id', 'reservation_id', 'generation_id', 'budget_charge_usd',
           'local_day', 'basis', 'design_approval_sha256', 'evidence_sha256')
EXPECTED = (CALL, RESERVATION, GENERATION, '0.014', DAY, BASIS, DESIGN_SHA, EVIDENCE_SHA)
DDL = '''CREATE TABLE aiu06_conservative_charges (
    request_id TEXT PRIMARY KEY REFERENCES calls(request_id),
    reservation_id TEXT NOT NULL UNIQUE REFERENCES aiu04_reservations(id),
    generation_id TEXT NOT NULL UNIQUE, budget_charge_usd TEXT NOT NULL,
    local_day TEXT NOT NULL, basis TEXT NOT NULL,
    design_approval_sha256 TEXT NOT NULL, evidence_sha256 TEXT NOT NULL)'''
FIXTURE_LABEL = 'AIU06_CONSERVATIVE_DESIGN_ONLY'
FIXTURE_ROOT = Path(__file__).resolve().parents[2] / 'tmp/aiu-staging/aiu04/runs'


class CandidateBlocked(RuntimeError):
    pass


def require(condition, code):
    if not condition:
        raise CandidateBlocked(code)


def raw_claim(db):
    rows = db.execute('''SELECT r.id,r.branch,r.phase,r.bound_usd,r.state,r.call_id,
        r.local_day,c.state,c.reserved_usd,c.actual_cost_usd,s.policy_name,
        s.started_at_utc,s.local_day,s.observation_json FROM aiu04_reservations r
        JOIN calls c ON c.request_id=r.call_id
        JOIN standing_calls s ON s.request_id=c.request_id WHERE r.id=?''', (RESERVATION,)).fetchall()
    expected = (RESERVATION, BRANCH, 'extraction', '0.014', 'DISPATCHED', CALL, DAY,
                'UNKNOWN', '0.014', None, POLICY, '2026-10-30T09:12:39.768712+00:00', DAY, None)
    require(rows == [expected], 'EXACT_RAW_CLAIM_CHANGED')
    return expected


def validated_charge(db):
    exists = db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (TABLE,)).fetchone()
    if not exists:
        return Decimal(0)
    require(tuple(r[1] for r in db.execute('PRAGMA table_info(' + TABLE + ')')) == COLUMNS,
            'CONSERVATIVE_SCHEMA_INVALID')
    rows = db.execute('SELECT * FROM ' + TABLE).fetchall()
    # An empty partially deployed table cannot imply resolution or release.
    if not rows:
        return Decimal(0)
    require(rows == [EXPECTED], 'CONSERVATIVE_AUDIT_INVALID')
    raw_claim(db)
    return BOUND


def add_fixture_charge(db):
    """Offline transactional prototype, including replay; NEVER a live writer."""
    location = db.execute('PRAGMA database_list').fetchone()[2]
    require(bool(location) and Path(location).resolve().is_relative_to(FIXTURE_ROOT.resolve()),
            'FIXTURE_PATH_REQUIRED')
    marker = db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='conservative_fixture'").fetchone()
    require(marker and db.execute('SELECT label FROM conservative_fixture').fetchall() == [(FIXTURE_LABEL,)],
            'FIXTURE_MARKER_REQUIRED')
    require(not db.in_transaction, 'CALLER_TRANSACTION_ACTIVE')
    db.execute('BEGIN IMMEDIATE')
    try:
        raw_claim(db)
        if validated_charge(db):
            db.commit()
            return 'ALREADY_PRESENT'
        exists = db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (TABLE,)).fetchone()
        if not exists:
            db.execute(DDL)
        db.execute('INSERT INTO ' + TABLE + ' VALUES(?,?,?,?,?,?,?,?)', EXPECTED)
        validated_charge(db)
        db.commit()
        return 'ADDED_TO_FIXTURE_ONLY'
    except Exception:
        db.rollback()
        raise


def project_summary(db, base):
    """Candidate contract for ALL standing/shared readers, not wired in yet.

    Actual counters remain actual-only. New explicit counters represent the
    budget charge and API-key liability, so a resolved audit grants no quota.
    """
    result = deepcopy(base)
    charged = validated_charge(db)
    if not charged:
        return result
    today = charged if base['local_day'] == DAY else Decimal(0)
    unresolved = Decimal(base['unresolved_reserved_usd']) - charged
    require(unresolved >= 0 and base['unresolved'] >= 1, 'SUMMARY_RAW_LIABILITY_MISMATCH')
    branch = Decimal(base['branch_reserved_usd'])
    historical = Decimal(base['historical_outside_policy_usd'])
    available = min(Decimal(base['budget_usd']) - Decimal(base['actual_reported_usd']) - today - unresolved,
                    Decimal(base['lifetime_budget_usd']) - Decimal(base['total_actual_reported_usd']) - charged - unresolved)
    # Preserve any stricter deductions already made by a compatible reader;
    # this design must not silently fix unrelated accounting differences.
    available = min(max(Decimal(0), available - branch - historical),
                    Decimal(base['available_usd']) + charged - today)
    raw_unknown = db.execute("SELECT count(*) FROM calls c JOIN standing_calls s ON s.request_id=c.request_id WHERE s.policy_name=? AND c.state='UNKNOWN'", (POLICY,)).fetchone()[0]
    result.update(raw_unresolved_calls=base['unresolved'], raw_unknown_calls=raw_unknown,
                  accounting_resolved_unknown_calls=1,
                  unresolved=base['unresolved'] - 1, unresolved_reserved_usd=str(unresolved),
                  conservative_charged_usd=str(today), total_conservative_charged_usd=str(charged),
                  unverified_key_liability_usd=str(charged),
                  available_usd=str(available))
    return result


def key_liability(summary):
    return sum((Decimal(summary.get(k, '0')) for k in (
        'unresolved_reserved_usd', 'branch_reserved_usd',
        'historical_outside_policy_usd', 'unverified_key_liability_usd')), Decimal(0))


def exact_baseline_exception(db, reservation_id):
    """Only a future grant's baseline may use this; no expired-turn replay."""
    return reservation_id == RESERVATION and validated_charge(db) == BOUND
