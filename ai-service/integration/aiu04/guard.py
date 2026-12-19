"""Atomic branch guard for explicit providers and shared or synthetic accounting.

No caller acquires live authority here; live provider/ledger factories both
require an injected AIU-06 authorization gate. No retries or fallback paths.
"""
from dataclasses import dataclass
from contextlib import contextmanager,closing
from decimal import Decimal
import json
from pathlib import Path
import sqlite3
import threading
import time
from uuid import uuid4


class GuardError(RuntimeError):
    pass


class ProviderRejected(GuardError):
    """A bounded, validated HTTP 429 error before generation, never a timeout."""
    def __init__(self,response_sha256,retry_after_seconds):
        super().__init__('PROVIDER_RATE_LIMITED')
        self.response_sha256=response_sha256
        self.retry_after_seconds=retry_after_seconds


@dataclass(frozen=True)
class CallSpec:
    phase: str
    input_bytes: int = 48000
    output_tokens: int = 600
    synthetic_bound: str = '0.001'


@dataclass(frozen=True)
class ProviderReply:
    content: str
    cost: str = '0.0001'
    input_tokens: int = 100
    output_tokens: int = 100
    generation_id: str | None = None
    model: str | None = None
    endpoint: str | None = None
    duration_ms: float | None = None


# Retain existing fixture imports without labeling production replies as fake.
FakeReply=ProviderReply


class ScriptedClient:
    """Fixtures only; no SDK, URLs, keys, env lookup, retry or fallback."""
    def __init__(self, replies):
        self.replies = {k:list(v) for k,v in replies.items()} if isinstance(replies,dict) else list(replies)
        self.calls = []
        self._lock = threading.Lock()

    def dispatch(self, phase, messages, *, output_tokens, timeout):
        with self._lock:
            self.calls.append(dict(phase=phase,output_tokens=output_tokens,timeout=timeout))
            replies=self.replies.get(phase,[]) if isinstance(self.replies,dict) else self.replies
            if not replies: raise GuardError('FAKE_RESPONSE_MISSING')
            result = replies.pop(0)
        if isinstance(result, Exception): raise result
        return result


class SyntheticBudget:
    LABEL = 'SYNTHETIC_NO_PAID_GRANT'

    def __init__(self, path, *, cap='0.01', create=False):
        self.path = Path(path).resolve()
        self.cap = Decimal(cap)
        if not self.cap.is_finite() or self.cap <= 0: raise GuardError('SYNTHETIC_CAP_INVALID')
        if create:
            self.path.parent.mkdir(parents=True,exist_ok=True)
            with self.path.open('xb'): pass
            with self._connect() as db:
                db.executescript('''CREATE TABLE policy(label TEXT PRIMARY KEY, cap TEXT NOT NULL, unsafe INTEGER NOT NULL DEFAULT 0);
                    CREATE TABLE calls(id TEXT PRIMARY KEY, branch TEXT NOT NULL, phase TEXT NOT NULL,
                        bound TEXT NOT NULL,state TEXT NOT NULL,cost TEXT);''')
                db.execute('INSERT INTO policy(label,cap) VALUES(?,?)',(self.LABEL,str(self.cap)))
        with self._connect() as db:
            if db.execute('SELECT label,cap FROM policy').fetchall() != [(self.LABEL,str(self.cap))]:
                raise GuardError('SYNTHETIC_LEDGER_IDENTITY_INVALID')

    @contextmanager
    def _connect(self):
        if not self.path.exists(): raise GuardError('SYNTHETIC_LEDGER_MISSING')
        db=sqlite3.connect(self.path.as_uri()+'?mode=rw',uri=True,timeout=3)
        try:
            with db: yield db
        finally: db.close()

    def summary(self):
        with self._connect() as db:
            rows = db.execute('SELECT state,bound,cost FROM calls').fetchall()
        used = sum((Decimal(c) if s=='COMPLETED' else max(Decimal(b),Decimal(c) if c is not None else Decimal(0)) if s!='RELEASED' else Decimal(0) for s,b,c in rows),Decimal(0))
        return dict(label=self.LABEL,used=str(used),cap=str(self.cap),states=[s for s,_,_ in rows])

    def reserve(self, specs):
        branch = str(uuid4())
        with self._connect() as db:
            db.execute('BEGIN IMMEDIATE')
            if db.execute('SELECT unsafe FROM policy').fetchone()!=(0,):raise GuardError('ACCOUNTING_UNSAFE')
            rows = db.execute('SELECT state,bound,cost FROM calls').fetchall()
            used = sum((Decimal(c) if s=='COMPLETED' else max(Decimal(b),Decimal(c) if c is not None else Decimal(0)) if s!='RELEASED' else Decimal(0) for s,b,c in rows),Decimal(0))
            total = sum((Decimal(s.synthetic_bound) for s in specs),Decimal(0))
            if used+total > self.cap: raise GuardError('BUDGET_BLOCKED')
            ids = {}
            for spec in specs:
                cid = str(uuid4()); ids[spec.phase] = cid
                db.execute("INSERT INTO calls VALUES(?,?,?,?,'RESERVED',NULL)",(cid,branch,spec.phase,spec.synthetic_bound))
        return branch,ids

    def local_admission(self):
        # Advisory read only; reserve() repeats this under BEGIN IMMEDIATE.
        with closing(sqlite3.connect(self.path.as_uri()+'?mode=ro',uri=True,timeout=3)) as db:
            db.execute('PRAGMA query_only=ON');db.execute('BEGIN')
            if db.execute('SELECT unsafe FROM policy').fetchone()!=(0,):
                return dict(available=False,code='ACCOUNTING_UNSAFE')
            rows=db.execute('SELECT state,bound,cost FROM calls').fetchall()
            used=sum((Decimal(c) if s=='COMPLETED' else max(Decimal(b),Decimal(c) if c is not None else Decimal(0)) if s!='RELEASED' else Decimal(0) for s,b,c in rows),Decimal(0))
            return dict(available=used+Decimal('0.030')<=self.cap,code='READY' if used+Decimal('0.030')<=self.cap else 'BUDGET_BLOCKED')

    def dispatch(self, cid):
        with self._connect() as db:
            if db.execute("UPDATE calls SET state='DISPATCHED' WHERE id=? AND state='RESERVED'",(cid,)).rowcount!=1:
                raise GuardError('DISPATCH_ALREADY_USED')

    def settle(self, cid, cost):
        amount = Decimal(cost)
        with self._connect() as db:
            db.execute('BEGIN IMMEDIATE')
            row = db.execute('SELECT state,bound FROM calls WHERE id=?',(cid,)).fetchone()
            if not row or row[0]!='DISPATCHED':raise GuardError('ACCOUNTING_INVALID')
            if not amount.is_finite() or not 0<=amount<=Decimal(row[1]):
                db.execute('UPDATE policy SET unsafe=1')
                if amount.is_finite() and amount>=0:
                    db.execute("UPDATE calls SET state='UNKNOWN',cost=? WHERE id=?",(str(amount),cid))
                db.commit()
                raise GuardError('ACCOUNTING_INVALID')
            db.execute("UPDATE calls SET state='COMPLETED',cost=? WHERE id=?",(str(amount),cid))

    def unknown(self, cid):
        with self._connect() as db:
            db.execute("UPDATE calls SET state='UNKNOWN' WHERE id=? AND state='DISPATCHED'",(cid,))

    def rejected(self,cid,error):
        with self._connect() as db:
            if db.execute("UPDATE calls SET state='FAILED_PROVIDER_429' WHERE id=? AND state='DISPATCHED'",(cid,)).rowcount!=1:
                raise GuardError('REJECTION_ACCOUNTING_FENCE')

    def release(self, branch):
        with self._connect() as db:
            db.execute("UPDATE calls SET state='RELEASED' WHERE branch=? AND state='RESERVED'",(branch,))

    def unresolved(self,cid):
        with self._connect() as db:
            row=db.execute('SELECT state FROM calls WHERE id=?',(cid,)).fetchone()
            return bool(row and row[0] in ('DISPATCHED','UNKNOWN'))


class GuardedTurn:
    def __init__(self,budget,client,specs,*,deadline,before_dispatch,clock=time.monotonic):
        from .provider import OpenRouterClient,FixtureOpenRouterClient, CEILINGS
        from .shared_accounting import SharedBudget,SharedAccountingFixture
        from continuous_demo.budget import DailyBudget
        allowed_budgets = (SyntheticBudget, SharedBudget, SharedAccountingFixture, DailyBudget)
        if type(client) not in (ScriptedClient,FixtureOpenRouterClient,OpenRouterClient) or type(budget) not in allowed_budgets:
            raise GuardError('D3B_LIVE_NOT_APPROVED')
        shared=isinstance(budget,SharedBudget)
        if shared and type(client) is not OpenRouterClient:raise GuardError('SHARED_PROVIDER_METADATA_REQUIRED')
        if bool(getattr(client,'is_live',False))!=bool(getattr(budget,'is_live',False)):
            raise GuardError('LIVE_SHARED_ACCOUNTING_REQUIRED')
        if getattr(client,'is_live',False) and client.authorize_live is not budget.authorize_live:
            raise GuardError('LIVE_AUTHORIZATION_BINDING_MISMATCH')
        if not specs or len({s.phase for s in specs})!=len(specs): raise GuardError('CALL_PLAN_INVALID')
        for s in specs:
            if (s.phase not in ('extraction','verifier') or type(s.output_tokens) is not int
                    or not 1<=s.output_tokens<=CEILINGS.get(s.phase,600) or not 1<=s.input_bytes<=65536
                    or not Decimal(s.synthetic_bound).is_finite() or Decimal(s.synthetic_bound)<=0):
                raise GuardError('CALL_PLAN_INVALID')
        self.budget,self.client,self.specs=budget,client,{s.phase:s for s in specs}
        self.deadline,self.clock,self.before_dispatch=deadline,clock,before_dispatch
        if shared:
            remaining=deadline-clock()
            if remaining<=0:raise GuardError('DEADLINE_BEFORE_ADMISSION')
            admitted=client.admission(timeout=min(90,remaining))
            if any(Decimal(s.synthetic_bound)<admitted['bounds'][s.phase] for s in specs):raise GuardError('BRANCH_RESERVATION_INSUFFICIENT')
            self.branch,self.ids=budget.reserve(specs,key_remaining=admitted['key_remaining'])
        else:self.branch,self.ids=budget.reserve(specs)
        self.dispatched=0; self.unresolved=False;self.observations=[]

    def call(self,phase,messages):
        from .provider import POST_SECONDS
        if phase not in self.specs: raise GuardError('CALL_PHASE_NOT_RESERVED')
        spec=self.specs[phase]
        if (not isinstance(messages,list) or not messages or any(not isinstance(m,dict) or set(m)!={'role','content'}
                or m['role'] not in ('system','user','assistant') or not isinstance(m['content'],str) for m in messages)):
            raise GuardError('TEXT_ONLY_REQUEST_REQUIRED')
        if len(json.dumps(messages,ensure_ascii=False,allow_nan=False).encode())>spec.input_bytes:
            raise GuardError('INPUT_BOUND_EXCEEDED')
        remaining=self.deadline-self.clock()
        if remaining<=0: raise GuardError('DEADLINE_BEFORE_DISPATCH')
        prepared=None
        try:
            if hasattr(self.client,'prepare'):
                prepared=self.client.prepare(phase,timeout=min(POST_SECONDS,remaining))
                if Decimal(spec.synthetic_bound)<prepared.bounds[phase]:raise GuardError('BRANCH_RESERVATION_INSUFFICIENT')
            remaining=self.deadline-self.clock()
            if remaining<=0: raise GuardError('DEADLINE_BEFORE_DISPATCH')
            self.before_dispatch()
            remaining=self.deadline-self.clock()
            if remaining<=0: raise GuardError('DEADLINE_BEFORE_DISPATCH')
            if getattr(self.budget,'requires_key_metadata',False):
                if prepared is None or prepared.key_remaining is None:raise GuardError('FRESH_KEY_METADATA_REQUIRED')
                self.budget.dispatch(self.ids[phase],key_remaining=prepared.key_remaining)
            else:self.budget.dispatch(self.ids[phase])
            self.dispatched+=1;self.unresolved=True
            try:
                remaining=self.deadline-self.clock()
                if remaining<=0:raise GuardError('DEADLINE_AFTER_DISPATCH_MARKER')
                kwargs=dict(output_tokens=spec.output_tokens,timeout=min(POST_SECONDS,remaining))
                if prepared is not None:kwargs['prepared']=prepared
                result=self.client.dispatch(phase,messages,**kwargs)
                from .provider import CONTEXT
                if (type(result) is not ProviderReply or not isinstance(result.content,str)
                        or len(result.content.encode())>1024*1024 or type(result.input_tokens) is not int
                        or not 0<=result.input_tokens<=CONTEXT or type(result.output_tokens) is not int
                        or not 0<=result.output_tokens<=spec.output_tokens):
                    raise GuardError('PROVIDER_RESPONSE_INVALID')
                self.budget.settle(self.ids[phase],result.cost)
                self.unresolved=False
                if result.model is not None:
                    safe=dict(model=result.model,endpoint=result.endpoint,prompt_tokens=result.input_tokens,
                        completion_tokens=result.output_tokens,actual_cost_usd=result.cost,state='COMPLETED',
                        generation_id=result.generation_id,provider_http_decode_ms=result.duration_ms,max_tokens=spec.output_tokens)
                    self.observations.append(dict(phase=phase,**safe))
                    if hasattr(self.budget,'observation'):self.budget.observation(self.ids[phase],safe)
                if self.clock()>self.deadline: raise GuardError('DEADLINE_AFTER_SETTLED')
                return result.content
            except ProviderRejected as exc:
                try:
                    self.budget.rejected(self.ids[phase],exc)
                    self.unresolved=self.budget.unresolved(self.ids[phase])
                except Exception:
                    self.budget.unknown(self.ids[phase]);self.unresolved=True
                    raise
                raise
            except Exception:
                try:
                    self.budget.unknown(self.ids[phase])
                    self.unresolved=self.budget.unresolved(self.ids[phase])
                except Exception:self.unresolved=True
                raise
        finally:
            if prepared is not None:self.client.discard(prepared)

    def close(self):
        self.budget.release(self.branch)
