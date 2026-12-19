"""Confirmed pre-generation refusals: full budget charge, actual remains NULL.

Only a new runtime observation permits this projection. Historical UNKNOWN
calls never qualify from an HTTP error string alone. All compatible readers
retain the full lifetime API-key liability and enforce the cooldown.
"""
from copy import deepcopy
from decimal import Decimal
import json,re
import hashlib
from pathlib import Path

FIELDS={'kind','http_status','response_sha256','retry_after_seconds'}
RECOVERED_FIELDS={'kind','http_status','request_id','evidence_sha256','retry_after_seconds'}
RECOVERY_SHA='d36a7e658dd950c7a89583f70a748a412cc30fbed767038b9e20a3ef7ea782ac'


def recovered_evidence():
    body=(Path(__file__).resolve().parents[2]/'integration/continuous_demo/recovered-http429-20261121.json').read_bytes()
    if hashlib.sha256(body).hexdigest()!=RECOVERY_SHA:raise RuntimeError('PROVIDER_REJECTION_EVIDENCE_CHANGED')
    return json.loads(body)


def validate(value):
    if isinstance(value,dict) and value.get('kind')=='RECOVERED_HTTP429_HEADER_V1':
        packet=recovered_evidence()
        if (set(value)!=RECOVERED_FIELDS or value['http_status']!=429 or value['retry_after_seconds']!=60
                or value['request_id']!=packet['request_id'] or value['evidence_sha256']!=RECOVERY_SHA):
            raise RuntimeError('PROVIDER_REJECTION_OBSERVATION_INVALID')
        return value
    if not (isinstance(value,dict) and set(value) in (FIELDS,FIELDS|{'diagnostic'}) and value['kind']=='PRE_GENERATION_REJECTION_V1'
            and type(value['http_status']) is int and value['http_status']==429
            and isinstance(value['response_sha256'],str) and re.fullmatch('[0-9a-f]{64}',value['response_sha256'])
            and type(value['retry_after_seconds']) is int and 1<=value['retry_after_seconds']<=3600):
        raise RuntimeError('PROVIDER_REJECTION_OBSERVATION_INVALID')
    if 'diagnostic' in value:
        diag=value['diagnostic'];terms={'rate','credit','quota','capacity','tokens','requests','context','gateway'}
        if not (isinstance(diag,dict) and set(diag)=={'limit_source','upstream_near_ai','terms'}
                and diag['limit_source'] in ('UNSPECIFIED','openrouter_in_flight_budget','openrouter_key_limit','openrouter_credits')
                and type(diag['upstream_near_ai']) is bool and isinstance(diag['terms'],dict)
                and set(diag['terms'])==terms and all(type(v) is bool for v in diag['terms'].values())):
            raise RuntimeError('PROVIDER_REJECTION_DIAGNOSTIC_INVALID')
    return value


def project_summary(db,base):
    if not db.execute("SELECT 1 FROM sqlite_master WHERE name='aiu04_reservations' AND type='table'").fetchone():return base
    candidates=db.execute("SELECT c.reserved_usd,c.actual_cost_usd,s.local_day,s.observation_json,r.state,r.bound_usd,c.request_id "
        "FROM calls c JOIN standing_calls s ON s.request_id=c.request_id "
        "JOIN aiu04_reservations r ON r.call_id=c.request_id "
        "WHERE c.state='UNKNOWN' AND s.observation_json IS NOT NULL AND s.policy_name=?",(base['policy'],)).fetchall()
    rows=[r for r in candidates if isinstance(json.loads(r[3]),dict) and json.loads(r[3]).get('kind') in ('PRE_GENERATION_REJECTION_V1','RECOVERED_HTTP429_HEADER_V1')]
    if not rows:return base
    for bound,actual,day,observation,state,reserved,request in rows:
        if actual is not None or state!='DISPATCHED' or bound!=reserved or not Decimal(bound).is_finite() or Decimal(bound)<=0:
            raise RuntimeError('PROVIDER_REJECTION_RAW_INVALID')
        safe=validate(json.loads(observation or 'null'))
        if safe['kind']=='RECOVERED_HTTP429_HEADER_V1':
            from .conservative_dialogue import RAW_SQL
            expected=list(recovered_evidence()['raw_row']);expected[-1]=observation
            if request!=safe['request_id'] or db.execute(RAW_SQL,(request,)).fetchall()!=[tuple(expected)]:
                raise RuntimeError('PROVIDER_REJECTION_RECOVERED_RAW_CHANGED')
    charge=sum((Decimal(r[0]) for r in rows),Decimal(0))
    today=sum((Decimal(r[0]) for r in rows if r[2]==base['local_day']),Decimal(0))
    unresolved=Decimal(base['unresolved_reserved_usd'])-charge
    if unresolved<0 or base['unresolved']<len(rows):raise RuntimeError('PROVIDER_REJECTION_LIABILITY_INVALID')
    result=deepcopy(base)
    result.update(unresolved=base['unresolved']-len(rows),unresolved_reserved_usd=str(unresolved),
        conservative_charged_usd=str(Decimal(base.get('conservative_charged_usd','0'))+today),
        total_conservative_charged_usd=str(Decimal(base.get('total_conservative_charged_usd','0'))+charge),
        unverified_key_liability_usd=str(Decimal(base.get('unverified_key_liability_usd','0'))+charge),
        confirmed_provider_rejections=len(rows))
    # available stays at the stricter original full-bound deduction, including
    # across days. No refund, quota replenishment, or assumed zero actual.
    return result
