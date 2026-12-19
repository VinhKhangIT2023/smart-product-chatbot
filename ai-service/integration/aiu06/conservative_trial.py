"""Read-only projection for the exact full-bound hold from the user-authorized Chutes pilot.

Raw provider results remain UNKNOWN/actual NULL. An exact additive audit moves
the full hold into conservative budget usage, preserving API-key liability.
"""
from copy import deepcopy
from decimal import Decimal
import hashlib
import json
from pathlib import Path

SCOPE_PATH=Path(__file__).resolve().parents[2]/'integration/continuous_demo/conservative-trial-timeout-20261121.json'
SCOPE_SHA='747900cbd5e252fc508e2590379fe11df0e170f4693910d497473948ad9f19cf'
TABLE='trial_timeout_conservative_charges'
COLUMNS=('request_id','reservation_id','budget_charge_usd','basis','scope_sha256','raw_sha256')
DDL='''CREATE TABLE trial_timeout_conservative_charges (
    request_id TEXT PRIMARY KEY REFERENCES calls(request_id),
    reservation_id TEXT NOT NULL UNIQUE REFERENCES aiu04_reservations(id),
    budget_charge_usd TEXT NOT NULL, basis TEXT NOT NULL,
    scope_sha256 TEXT NOT NULL, raw_sha256 TEXT NOT NULL)'''
RAW_SQL='''SELECT r.id,r.branch,r.phase,r.bound_usd,r.state,r.call_id,r.local_day,
    c.state,c.reserved_usd,c.actual_cost_usd,s.policy_name,s.started_at_utc,s.local_day,s.observation_json
    FROM aiu04_reservations r JOIN calls c ON c.request_id=r.call_id
    JOIN standing_calls s ON s.request_id=c.request_id WHERE c.request_id=?'''


class ConservativeTrialBlocked(RuntimeError):
    pass


def require(value,code):
    if not value:raise ConservativeTrialBlocked(code)


def scope():
    body=SCOPE_PATH.read_bytes()
    require(hashlib.sha256(body).hexdigest()==SCOPE_SHA,'TRIAL_CONSERVATIVE_SCOPE_CHANGED')
    return json.loads(body)


def raw_digest(row):
    return hashlib.sha256(json.dumps(row,ensure_ascii=False,separators=(',',':')).encode()).hexdigest()


def expected_audit(packet):
    return sorted((r[5],r[0],r[3],packet['basis'],SCOPE_SHA,raw_digest(r)) for r in packet['rows'])


def validated_rows(db):
    if not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",(TABLE,)).fetchone():return []
    require(tuple(r[1] for r in db.execute('PRAGMA table_info('+TABLE+')'))==COLUMNS,'TRIAL_CONSERVATIVE_SCHEMA_CHANGED')
    rows=db.execute('SELECT * FROM '+TABLE+' ORDER BY request_id').fetchall()
    if not rows:return []
    packet=scope()
    require(rows==expected_audit(packet),'TRIAL_CONSERVATIVE_AUDIT_CHANGED')
    for expected in packet['rows']:
        require(db.execute(RAW_SQL,(expected[5],)).fetchall()==[tuple(expected)],'TRIAL_CONSERVATIVE_RAW_CHANGED')
    return packet['rows']


def project_summary(db,base):
    rows=validated_rows(db)
    if not rows:return base
    result=deepcopy(base)
    charge=sum((Decimal(row[3]) for row in rows),Decimal(0))
    today=sum((Decimal(row[3]) for row in rows if row[6]==base['local_day']),Decimal(0))
    unresolved=Decimal(base['unresolved_reserved_usd'])-charge
    require(unresolved>=0 and base['unresolved']>=len(rows),'TRIAL_CONSERVATIVE_LIABILITY_MISMATCH')
    daily=Decimal(base.get('conservative_charged_usd','0'))+today
    lifetime=Decimal(base.get('total_conservative_charged_usd','0'))+charge
    branch=Decimal(base['branch_reserved_usd']);outside=Decimal(base['historical_outside_policy_usd'])
    available=min(Decimal(base['available_usd']),
        max(Decimal(0),min(Decimal(base['budget_usd'])-Decimal(base['actual_reported_usd'])-daily-unresolved,
            Decimal(base['lifetime_budget_usd'])-Decimal(base['total_actual_reported_usd'])-lifetime-unresolved)-branch-outside))
    raw_unknown=db.execute("SELECT COUNT(*) FROM calls c JOIN standing_calls s ON s.request_id=c.request_id WHERE s.policy_name=? AND c.state='UNKNOWN'",(base['policy'],)).fetchone()[0]
    result.update(raw_unresolved_calls=base.get('raw_unresolved_calls',base['unresolved']),
        raw_unknown_calls=base.get('raw_unknown_calls',raw_unknown),
        accounting_resolved_unknown_calls=base.get('accounting_resolved_unknown_calls',0)+len(rows),
        unresolved=base['unresolved']-len(rows),unresolved_reserved_usd=str(unresolved),
        conservative_charged_usd=str(daily),total_conservative_charged_usd=str(lifetime),
        unverified_key_liability_usd=str(Decimal(base.get('unverified_key_liability_usd','0'))+charge),
        available_usd=str(available))
    return result
