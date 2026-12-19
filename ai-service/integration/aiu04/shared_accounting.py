"""Shared branch accounting and compatible legacy reader, no implicit DDL.

Live construction requires an injected authorization gate. Current launchers
only construct labeled fixtures; deployment/paid approval belongs to AIU-06.
"""
from contextlib import closing,contextmanager
from datetime import datetime,timedelta,timezone
from decimal import Decimal
from pathlib import Path
import sqlite3
import json
from uuid import uuid4
from src.standing_budget import StandingBudget,POLICY
from aiu06.conservative_accounting_reader import project_summary, key_liability
from src.development_budget import BudgetBlocked,amount,MODEL,MAX_REQUESTS,BUDGET,bounded_endpoint_cost,bounded_key_remaining

LABEL='SYNTHETIC_NO_PAID_GRANT'
ROOT=Path(__file__).resolve().parents[2]/'tmp/aiu-staging/aiu04'
DDL='''CREATE TABLE aiu04_reservations(
    id TEXT PRIMARY KEY, branch TEXT NOT NULL, phase TEXT NOT NULL,
    bound_usd TEXT NOT NULL, state TEXT NOT NULL CHECK(state IN ('RESERVED','DISPATCHED','SETTLED','RELEASED')),
    call_id TEXT UNIQUE REFERENCES calls(request_id), local_day TEXT NOT NULL);
CREATE INDEX aiu04_branch ON aiu04_reservations(branch);'''


def fixture_path(path):
    path=Path(path).resolve()
    if not path.is_relative_to(ROOT.resolve()):raise BudgetBlocked('REAL_LEDGER_NOT_AUTHORIZED')
    return path


def create_fixture(path,clock):
    path=fixture_path(path);path.parent.mkdir(parents=True,exist_ok=True)
    with path.open('xb'):pass
    with closing(sqlite3.connect(path)) as db,db:
        db.execute('CREATE TABLE fixture_identity(label TEXT PRIMARY KEY)');db.execute('INSERT INTO fixture_identity VALUES(?)',(LABEL,))
    legacy=StandingBudget(path,clock=clock)
    # No activate/grant, no real claims copied. Exact legacy schema/constants are
    # represented by labeled synthetic rows solely to exercise old/new readers.
    with legacy._connect() as db:
        db.execute('INSERT INTO standing_policy VALUES(1,?,?,?,?,?,?,?,?)',(POLICY,LABEL,clock().isoformat(),200,'0.30','2.00',3,60))
        db.execute('INSERT INTO standing_control(id) VALUES(1)')
        db.executescript(DDL)
    return SharedAccountingFixture(path,clock=clock)


class ExistingLedgerReader(StandingBudget):
    """Same old policy/settlements, with no constructor DDL or renewal."""
    def __init__(self,path,clock,*,authorize_live=None,summary_adapter=None):
        self.path,self.clock=Path(path).resolve(),clock
        self.authorize_live,self.summary_adapter=authorize_live,summary_adapter

    @contextmanager
    def _connect(self):
        if self.authorize_live is not None:self.authorize_live()
        db=sqlite3.connect(self.path.as_uri()+'?mode=rw',uri=True,timeout=3)
        try:
            db.execute('PRAGMA foreign_keys=ON')
            with db:yield db
        finally:db.close()

    def _summary(self,db):
        base=StandingBudget._summary(self,db)
        return self.summary_adapter(db,base) if self.summary_adapter else base

    def reserve(self,metadata,endpoint_metadata=None):
        # Future legacy callers keep their 600-token endpoint policy but must
        # account pending new-engine branches in the same atomic transaction.
        if self.summary_adapter is None:raise BudgetBlocked('COMPATIBLE_READER_REQUIRED')
        if self.authorize_live is not None:raise BudgetBlocked('AIU06_GRANT_EXCLUDES_LEGACY_RESERVE')
        bound=bounded_endpoint_cost(endpoint_metadata)
        remaining=bounded_key_remaining(metadata)
        with self._connect() as db:
            db.execute('BEGIN IMMEDIATE')
            summary=self._summary(db);self._admit(summary,bound,1)
            liability=key_liability(summary)
            if remaining-liability<bound:raise BudgetBlocked('KEY_QUOTA_NOT_READY')
            claim=str(uuid4());now=self.clock()
            db.execute("INSERT INTO calls VALUES(?,'CLAIMED',?,NULL)",(claim,str(bound)))
            db.execute('INSERT INTO standing_calls VALUES(?,?,?,?,NULL)',(claim,POLICY,now.isoformat(),summary['local_day']))
            return claim


class SharedBudget:
    requires_key_metadata=True

    def __init__(self,path,*,clock=lambda:datetime.now(timezone.utc),authorize_live=None):
        self.path=Path(path).resolve();self.clock=clock
        if not self.path.is_file():raise BudgetBlocked('SHARED_LEDGER_MISSING')
        with closing(sqlite3.connect(self.path.as_uri()+'?mode=ro',uri=True)) as db:
            names={r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
            self.is_live='fixture_identity' not in names
            if self.is_live:
                if not callable(authorize_live):raise BudgetBlocked('REAL_LEDGER_NOT_AUTHORIZED')
                authorize_live()
            elif (not self.path.is_relative_to(ROOT.resolve()) or db.execute('SELECT label FROM fixture_identity').fetchall()!=[(LABEL,)]):
                raise BudgetBlocked('SYNTHETIC_IDENTITY_REQUIRED')
            required={'policy','calls','manual_settlements','standing_policy','standing_calls','standing_control','aiu04_reservations'}
            if not required<=names:raise BudgetBlocked('SHARED_SCHEMA_NOT_READY')
            if db.execute('SELECT model,request_limit,budget_usd FROM policy WHERE id=1').fetchone()!=(MODEL,MAX_REQUESTS,str(BUDGET)):
                raise BudgetBlocked('SHARED_POLICY_IDENTITY_INVALID')
            columns=[r[1] for r in db.execute('PRAGMA table_info(aiu04_reservations)')]
            if columns!=['id','branch','phase','bound_usd','state','call_id','local_day']:raise BudgetBlocked('SHARED_SCHEMA_NOT_READY')
        self.authorize_live=authorize_live if self.is_live else None
        self.legacy=ExistingLedgerReader(self.path,clock,authorize_live=self.authorize_live)
        self.compatible_reader=ExistingLedgerReader(self.path,clock,authorize_live=self.authorize_live,summary_adapter=self._augment)
        self.summary() # verify existing policy and retained settlement audit

    def _augment(self,db,summary):
        self.legacy._accounting_records(db) # validates historical settlement audit
        rows=db.execute("SELECT bound_usd,local_day FROM aiu04_reservations WHERE state='RESERVED'").fetchall()
        reserved=sum((amount(r[0]) for r in rows),Decimal(0))
        historical=db.execute("SELECT c.reserved_usd,c.actual_cost_usd FROM calls c WHERE c.state!='COMPLETED' AND NOT EXISTS(SELECT 1 FROM standing_calls s WHERE s.request_id=c.request_id) AND NOT EXISTS(SELECT 1 FROM manual_settlements m WHERE m.request_id=c.request_id)").fetchall()
        outside=sum((max(amount(b),amount(c) if c is not None else Decimal(0)) for b,c in historical),Decimal(0))
        summary.update(available_usd=str(max(Decimal(0),amount(summary['available_usd'])-reserved-outside)),
            claims=summary['claims']+sum(day==summary['local_day'] for _,day in rows),
            branch_reserved_usd=str(reserved),historical_outside_policy_usd=str(outside),
            label='LIVE_SHARED_LEDGER' if self.is_live else LABEL)
        return project_summary(db, summary)

    def _summary(self,db):return self.compatible_reader._summary(db)

    def summary(self):
        with self.legacy._connect() as db:return self._summary(db)

    def local_admission(self):
        # No provider metadata/key request and no reservation/renewal/DDL.
        # authorize_live remains required for a real ledger, even a read.
        if self.authorize_live is not None:self.authorize_live()
        with closing(sqlite3.connect(self.path.as_uri()+'?mode=ro',uri=True,timeout=3)) as db:
            db.execute('PRAGMA query_only=ON');db.execute('BEGIN')
            state=self._summary(db)
            code=('ACCOUNTING_UNSAFE' if state['unsafe_cost'] else 'STANDING_PROVIDER_COOLDOWN' if state['paused']
                else 'STANDING_DAILY_CALL_LIMIT' if state['claims']+2>state['max_requests']
                else 'STANDING_BUDGET_EXHAUSTED' if amount(state['available_usd'])<Decimal('0.030') else 'READY')
            return dict(available=code=='READY',code=code)

    def reserve(self,specs,*,key_remaining):
        if not specs or len({s.phase for s in specs})!=len(specs):raise BudgetBlocked('SHARED_CALL_PLAN_INVALID')
        total=sum((amount(s.synthetic_bound) for s in specs),Decimal(0))
        branch=str(uuid4());ids={}
        if self.is_live:
            prepare=getattr(self.authorize_live,'prepare_spend',None)
            if not callable(prepare):raise BudgetBlocked('AIU06_SCOPED_RESERVATION_REQUIRED')
            prepare()  # Network/runtime checks run outside the SQLite write lock.
        with self.legacy._connect() as db:
            db.execute('BEGIN IMMEDIATE')
            summary=self._summary(db)
            if self.is_live:
                gate=getattr(self.authorize_live,'authorize_reserve',None)
                if not callable(gate):raise BudgetBlocked('AIU06_SCOPED_RESERVATION_REQUIRED')
                gate(db,specs,summary)
            if summary['paused'] or summary['unsafe_cost']:raise BudgetBlocked('SHARED_CIRCUIT_BLOCKED')
            if summary['claims']+len(specs)>summary['max_requests'] or amount(summary['available_usd'])<total:raise BudgetBlocked('SHARED_CAP_BLOCKED')
            # Fresh key metadata is required by real adapter. Fixture supplies
            # only a labeled synthetic number, never a key or a new grant.
            liability=key_liability(summary)
            if amount(key_remaining)-liability<total:raise BudgetBlocked('SHARED_KEY_QUOTA_BLOCKED')
            for spec in specs:
                rid=str(uuid4());ids[spec.phase]=rid
                db.execute("INSERT INTO aiu04_reservations VALUES(?,?,?,?,'RESERVED',NULL,?)",(rid,branch,spec.phase,spec.synthetic_bound,summary['local_day']))
            if self.is_live:self.authorize_live.bind_reservation(db,branch,ids)
        return branch,ids

    def dispatch(self,rid,*,key_remaining=None):
        if self.is_live:
            prepare=getattr(self.authorize_live,'prepare_spend',None)
            if not callable(prepare):raise BudgetBlocked('AIU06_SCOPED_DISPATCH_REQUIRED')
            prepare()
        with self.legacy._connect() as db:
            db.execute('BEGIN IMMEDIATE')
            row=db.execute('SELECT state,bound_usd FROM aiu04_reservations WHERE id=?',(rid,)).fetchone()
            if not row or row[0]!='RESERVED':raise BudgetBlocked('SHARED_DISPATCH_FENCE')
            summary=self._summary(db)
            if self.is_live:
                gate=getattr(self.authorize_live,'authorize_dispatch',None)
                if not callable(gate):raise BudgetBlocked('AIU06_SCOPED_DISPATCH_REQUIRED')
                gate(db,rid,summary)
            day=db.execute('SELECT local_day FROM aiu04_reservations WHERE id=?',(rid,)).fetchone()[0]
            extra=0 if day==summary['local_day'] else 1
            if summary['paused'] or summary['unsafe_cost'] or summary['claims']+extra>summary['max_requests']:
                raise BudgetBlocked('SHARED_DISPATCH_ADMISSION_BLOCKED')
            if key_remaining is None and self.is_live:raise BudgetBlocked('FRESH_KEY_METADATA_REQUIRED')
            if key_remaining is not None:
                liability=key_liability(summary)
                if amount(key_remaining)<liability:raise BudgetBlocked('SHARED_KEY_QUOTA_BLOCKED')
            call=str(uuid4());now=self.clock()
            db.execute("INSERT INTO calls VALUES(?,'CLAIMED',?,NULL)",(call,row[1]))
            db.execute('INSERT INTO standing_calls VALUES(?,?,?,?,NULL)',(call,POLICY,now.isoformat(),now.astimezone(timezone(timedelta(hours=7))).date().isoformat()))
            db.execute("UPDATE aiu04_reservations SET state='DISPATCHED',call_id=? WHERE id=?",(call,rid))
        return call

    def settle(self,rid,cost):
        with self.legacy._connect() as db:
            row=db.execute("SELECT call_id FROM aiu04_reservations WHERE id=? AND state='DISPATCHED'",(rid,)).fetchone()
        if not row:raise BudgetBlocked('SHARED_SETTLE_FENCE')
        # A crash after complete but before SETTLED still accounts calls once;
        # DISPATCHED reservations are never added a second time to liabilities.
        self.legacy.complete(row[0],cost)
        with self.legacy._connect() as db:db.execute("UPDATE aiu04_reservations SET state='SETTLED' WHERE id=?",(rid,))

    def unknown(self,rid):
        with self.legacy._connect() as db:
            row=db.execute("SELECT call_id FROM aiu04_reservations WHERE id=? AND state='DISPATCHED'",(rid,)).fetchone()
        if row:self.legacy.unknown(row[0])

    def rejected(self,rid,error):
        from aiu04.guard import ProviderRejected
        from aiu06.provider_rejections import validate
        if type(error) is not ProviderRejected:raise BudgetBlocked('PROVIDER_REJECTION_TYPE_INVALID')
        safe=dict(kind='PRE_GENERATION_REJECTION_V1',http_status=429,
            response_sha256=error.response_sha256,retry_after_seconds=error.retry_after_seconds)
        if hasattr(error,'safe_diagnostic'):safe['diagnostic']=error.safe_diagnostic
        validate(safe)
        with self.legacy._connect() as db:
            db.execute('BEGIN IMMEDIATE')
            row=db.execute("SELECT c.request_id FROM aiu04_reservations r JOIN calls c ON c.request_id=r.call_id "
                "JOIN standing_calls s ON s.request_id=c.request_id WHERE r.id=? AND r.state='DISPATCHED' "
                "AND c.state='CLAIMED' AND c.actual_cost_usd IS NULL AND s.observation_json IS NULL",(rid,)).fetchone()
            if not row:raise BudgetBlocked('PROVIDER_REJECTION_FENCE')
            db.execute("UPDATE calls SET state='UNKNOWN' WHERE request_id=?",row)
            db.execute('UPDATE standing_calls SET observation_json=? WHERE request_id=?',(json.dumps(safe,sort_keys=True),row[0]))
            until=(self.clock()+timedelta(seconds=error.retry_after_seconds)).isoformat()
            db.execute("UPDATE standing_control SET failures=failures+1,paused_until_utc=CASE "
                "WHEN paused_until_utc IS NULL OR paused_until_utc<? THEN ? ELSE paused_until_utc END WHERE id=1",(until,until))

    def release(self,branch):
        with self.legacy._connect() as db:
            db.execute("UPDATE aiu04_reservations SET state='RELEASED' WHERE branch=? AND state='RESERVED'",(branch,))

    def unresolved(self,rid):
        with self.legacy._connect() as db:
            row=db.execute('SELECT c.state,s.observation_json FROM aiu04_reservations r LEFT JOIN calls c ON c.request_id=r.call_id LEFT JOIN standing_calls s ON s.request_id=c.request_id WHERE r.id=?',(rid,)).fetchone()
            if row and row[0]=='UNKNOWN' and row[1]:
                from aiu06.provider_rejections import validate
                safe=json.loads(row[1])
                if isinstance(safe,dict) and safe.get('kind') in ('PRE_GENERATION_REJECTION_V1','RECOVERED_HTTP429_HEADER_V1'):
                    validate(safe);return False
            return bool(row and row[0] in ('CLAIMED','UNKNOWN'))

    def observation(self,rid,safe):
        with self.legacy._connect() as db:
            row=db.execute('SELECT call_id FROM aiu04_reservations WHERE id=?',(rid,)).fetchone()
        if row and row[0]:self.legacy.observation(row[0],dict(safe,claim_id=row[0]))


class SharedAccountingFixture(SharedBudget):
    """Backward-compatible explicit fixture factory, never a paid grant."""
    def __init__(self,path,*,clock=lambda:datetime.now(timezone.utc)):
        path=fixture_path(path)
        if not path.is_file():raise BudgetBlocked('SYNTHETIC_LEDGER_MISSING')
        with closing(sqlite3.connect(path.as_uri()+'?mode=ro',uri=True)) as db:
            if db.execute("SELECT 1 FROM sqlite_master WHERE name='fixture_identity'").fetchone() is None:
                raise BudgetBlocked('SYNTHETIC_IDENTITY_REQUIRED')
        super().__init__(path,clock=clock)
