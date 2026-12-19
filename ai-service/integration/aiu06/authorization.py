"""One bounded AIU06 paid window. Importing this module grants no authority.

Constructor/ledger cleanup authority is separate from active spend authority:
settlement and release remain possible after expiry, but new HTTP and monetary
claims require the approved window, scoped case and current runtime evidence.
"""
from contextlib import contextmanager,closing
from contextvars import ContextVar
from copy import deepcopy
from datetime import datetime,timedelta,timezone
from decimal import Decimal
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import threading
import time
from uuid import UUID
from aiu04.guard import GuardError
from aiu04.provider import MODEL,ENDPOINT,CEILINGS,INPUT_BYTES,PRICES

AI=Path(__file__).resolve().parents[2]
PRODUCT=AI.parent
PAID_ROOT=AI/'tmp/aiu-staging/aiu06/private/paid'
LEDGER=AI/'System_ChatBox/runtime-artifacts/development/qwen-budget.sqlite'
BOUNDS={'extraction':Decimal('.014'),'verifier':Decimal('.016')}
COMPATIBLE_READER_SHA='47a0908663e2b67c1dbc05a9b9762d2521c90e6aa5fcb33e3f8ff626977eb038'
CONSERVATIVE_HELPER_SHA='29ac34a33a15ff1b3115445a565a23532ea830dcf779d2e9b101aa3cb178409c'
LEGACY_ENTRY_SHA='b35bfffe0930175e7e1b69952a917db908f25efb827350ccd54763a6a0d4f04f'
ISOLATED_CALLERS='SERIAL_ISOLATED_NO_LEGACY'
ROLES={'engine','protocol','provider','accounting','live_gate','live_engine','live_entry','shared_entry',
       'bge_core','bge_worker','worker_entry','model_manifest','web_jar','web_reranker','legacy_reader','legacy_entry'}

def runtime_sources():
    paths=set()
    for name in ('aiu03','aiu04','aiu06'):
        paths.update(p for p in (AI/'integration'/name).rglob('*') if p.is_file() and p.suffix in ('.py','.json'))
    paths.update(AI/'scripts'/name for name in ('aiu06_engine_serve.py','aiu06_engine_service.ps1','aiu06_bge_worker.py','aiu06_bge_service.ps1','aiu06_paid_operator.py','aiu06_paid_operator.ps1',
        'aiu06_serial_serve.py','aiu06_serial_phase.py','aiu06_serial_service.ps1'))
    paths.add(PRODUCT/'web-platform/scripts/aiu06_service.ps1')
    paths.update(AI/'System_ChatBox/src'/name for name in (
        'standing_budget.py','development_budget.py','conservative_accounting.py'))
    paths.update(PRODUCT/'web-platform/docs/verification/evidence/2026-10-28-aiu-06'/name for name in ('paid-smoke.mjs','cdp.mjs'))
    return paths

def require(value,code):
    if not value:raise GuardError(code)


def isolated_callers(manifest):
    """Explicit exact-grant mode; never infer permission from a dead demo PID."""
    mode=manifest.get('caller_mode','RETAINED_LEGACY')
    require(mode in ('RETAINED_LEGACY',ISOLATED_CALLERS),'LIVE_CALLER_MODE_INVALID')
    retained=manifest.get('retained_python');legacy=manifest.get('legacy_process')
    if mode==ISOLATED_CALLERS:
        require(manifest.get('schema')=='aiu06-paid-grant-v2-serial' and
            manifest.get('driver')=='serial-http-no-browser' and legacy is None and retained==[],
            'LIVE_ISOLATED_CALLER_SCOPE_INVALID')
        return True
    require(isinstance(retained,list) and retained and isinstance(legacy,dict) and
        type(legacy.get('pid')) is int and legacy['pid'] in {row['pid'] for row in retained},
        'LIVE_CALLER_INVENTORY_REQUIRED')
    return False

def sha(path):
    with Path(path).open('rb') as stream:return hashlib.file_digest(stream,'sha256').hexdigest()

def read(path):
    from aiu04.verifier import strict_json
    return strict_json(Path(path).read_text(encoding='utf-8-sig'),limit=1024*1024)

def amount(value):
    try:
        require(type(value) in (str,int),'LIVE_AMOUNT_INVALID')
        result=Decimal(value)
        require(result.is_finite() and result>=0,'LIVE_AMOUNT_INVALID')
        return result
    except (ArithmeticError,ValueError):raise GuardError('LIVE_AMOUNT_INVALID') from None

def process_time(pid):
    """Native creation time in whole microseconds since 1601; no subprocess."""
    import ctypes
    from ctypes import wintypes
    require(type(pid) is int and pid>0,'LIVE_PROCESS_INVALID')
    class FT(ctypes.Structure):_fields_=[('low',wintypes.DWORD),('high',wintypes.DWORD)]
    kernel=ctypes.windll.kernel32
    kernel.OpenProcess.argtypes=(wintypes.DWORD,wintypes.BOOL,wintypes.DWORD);kernel.OpenProcess.restype=wintypes.HANDLE
    kernel.GetProcessTimes.argtypes=(wintypes.HANDLE,ctypes.POINTER(FT),ctypes.POINTER(FT),ctypes.POINTER(FT),ctypes.POINTER(FT))
    kernel.CloseHandle.argtypes=(wintypes.HANDLE,)
    handle=kernel.OpenProcess(0x1000,False,pid);require(bool(handle),'LIVE_PROCESS_NOT_RUNNING')
    try:
        values=[FT() for _ in range(4)]
        require(bool(kernel.GetProcessTimes(handle,*[ctypes.byref(v) for v in values])),'LIVE_PROCESS_TIME_UNAVAILABLE')
        return ((values[0].high<<32)|values[0].low)//10
    finally:kernel.CloseHandle(handle)

def iso_process_time(value):
    date=datetime.fromisoformat(value.replace('Z','+00:00')).astimezone(timezone.utc)
    delta=date-datetime(1601,1,1,tzinfo=timezone.utc)
    return (delta.days*86400+delta.seconds)*1000000+delta.microseconds

def python_processes():
    """Native process snapshot, without reading argv/env or spawning a shell.

    Layout/API: Microsoft PROCESSENTRY32W / Process32FirstW documentation.
    An unexpected Python process blocks spending until inventory is reviewed.
    """
    import ctypes
    from ctypes import wintypes
    class Entry(ctypes.Structure):
        _fields_=[('size',wintypes.DWORD),('usage',wintypes.DWORD),('pid',wintypes.DWORD),('heap',ctypes.c_size_t),
            ('module',wintypes.DWORD),('threads',wintypes.DWORD),('parent',wintypes.DWORD),('priority',wintypes.LONG),('flags',wintypes.DWORD),('exe',wintypes.WCHAR*260)]
    kernel=ctypes.WinDLL('kernel32',use_last_error=True)
    kernel.CreateToolhelp32Snapshot.argtypes=(wintypes.DWORD,wintypes.DWORD);kernel.CreateToolhelp32Snapshot.restype=wintypes.HANDLE
    for name in ('Process32FirstW','Process32NextW'):
        fn=getattr(kernel,name);fn.argtypes=(wintypes.HANDLE,ctypes.POINTER(Entry));fn.restype=wintypes.BOOL
    kernel.CloseHandle.argtypes=(wintypes.HANDLE,)
    handle=kernel.CreateToolhelp32Snapshot(2,0)
    require(handle not in (None,ctypes.c_void_p(-1).value),'LIVE_PROCESS_INVENTORY_UNAVAILABLE')
    try:
        entry=Entry();entry.size=ctypes.sizeof(Entry);require(bool(kernel.Process32FirstW(handle,ctypes.byref(entry))),'LIVE_PROCESS_INVENTORY_UNAVAILABLE')
        result={}
        while True:
            if entry.exe.casefold().startswith('python') and entry.exe.casefold().endswith('.exe'):result[int(entry.pid)]=int(entry.parent)
            if not kernel.Process32NextW(handle,ctypes.byref(entry)):
                require(ctypes.get_last_error()==18,'LIVE_PROCESS_INVENTORY_UNAVAILABLE');break
        return result
    finally:kernel.CloseHandle(handle)

class RuntimeEvidence:
    """Concrete checks against owned processes, pinned files, SQL and scorer."""
    def __init__(self,manifest,control,worker):
        self.manifest=deepcopy(manifest);self.control=control;self.worker=worker
        self.budget=None

    def verify(self,*,need_web):
        m=self.manifest
        current={p.relative_to(PRODUCT).as_posix():sha(p) for p in runtime_sources()}
        require(current==m['source_pins'],'LIVE_SOURCE_SET_CHANGED')
        for row in m['files'].values():
            path=Path(row['path']).resolve()
            require(path.is_relative_to(PRODUCT.resolve()) and sha(path)==row['sha256'],'LIVE_SOURCE_PIN_CHANGED')
        legacy=m['legacy_process']
        require(process_time(legacy['pid'])==iso_process_time(legacy['started_at_utc']),'LIVE_LEGACY_PROCESS_CHANGED')
        allowed=set()
        for item in m['retained_python']:
            require(process_time(item['pid'])==iso_process_time(item['started_at_utc']) and sha(item['script'])==item['script_sha256'],'LIVE_RETAINED_CALLER_CHANGED')
            allowed.add(item['pid'])
        for role,receipt in m['runtime_receipts'].items():
            if role=='web' and not need_web:continue
            record=read(receipt)
            require(process_time(record['pid'])==iso_process_time(record['started_at_utc']),'LIVE_RUNTIME_PROCESS_CHANGED')
            if role in ('ai','bge'):
                allowed.update((record['pid'],record['launcher_pid']))
                require(process_time(record['launcher_pid'])==iso_process_time(record['launcher_started_at_utc']),'LIVE_RUNTIME_PROCESS_CHANGED')
            if role=='ai':require(record['pid']==os.getpid(),'LIVE_RUNTIME_NOT_SELF')
            if role=='web':
                require(Path(record['artifact']).resolve()==Path(m['files']['web_jar']['path']).resolve() and
                    record['sha256'].lower()==m['files']['web_jar']['sha256'].lower() and
                    record['mode']=='GUARDED_SHARED_LEDGER','LIVE_WEB_ARTIFACT_CHANGED')
        require(set(python_processes())==allowed,'LIVE_UNREVIEWED_PYTHON_CALLER')
        pointer=self.control.pointer();catalog=m['catalog']
        require((pointer['active_version'],pointer['manifest_sha256'],pointer['revision'])==
            (catalog['version'],catalog['manifest_sha256'],catalog['ai_revision']),'LIVE_CATALOG_CHANGED')
        proof=Path(catalog['proof_path']).resolve()
        require(proof.is_relative_to((AI/'tmp/aiu-staging/aiu03/artifacts').resolve()) and
            sha(proof)==catalog['proof_sha256'],'LIVE_PROOF_CHANGED')
        require(self.worker.identity==m['bge_identity'] and self.worker.ready(),'LIVE_BGE_NOT_READY')
        if not need_web:
            require(self.budget is not None,'LIVE_BUDGET_EVIDENCE_REQUIRED')
            summary=self.budget.summary()
            require(amount(summary['unresolved_reserved_usd'])==0 and not summary['unsafe_cost'] and not summary['paused'],'LIVE_LEDGER_DRAIN_REQUIRED')
            require(amount(summary['branch_reserved_usd'])==0 and amount(summary['historical_outside_policy_usd'])==0,'LIVE_LEDGER_DRAIN_REQUIRED')
            require(amount(summary['available_usd'])>=LiveGrant.MAX_USD and summary['claims']+LiveGrant.MAX_CALLS<=summary['max_requests'],'LIVE_STANDING_CAP_NOT_READY')

class LiveGrant:
    MAX_CALLS=5
    MAX_USD=Decimal('.08')
    MAX_METADATA=18
    WINDOW=900
    SERIAL_WINDOW=1800  # New exact grant required; never renew a consumed window.

    def __init__(self,manifest_path,approval_path,evidence,*,clock=lambda:datetime.now(timezone.utc)):
        self.path=Path(manifest_path).resolve();self.approval_path=Path(approval_path).resolve();self.clock=clock
        self.manifest=read(self.path);self.manifest_sha=sha(self.path)
        self._schema()
        self.window_seconds=self.SERIAL_WINDOW if self.manifest['schema']=='aiu06-paid-grant-v2-serial' else self.WINDOW
        if self.manifest['schema']=='aiu06-paid-grant-v2-serial':
            from .serial_live import SerialRuntimeEvidence
            concrete=SerialRuntimeEvidence
        else:concrete=RuntimeEvidence
        require(type(evidence) is concrete and evidence.manifest==self.manifest,'LIVE_CONCRETE_EVIDENCE_REQUIRED')
        self.evidence=evidence;self._approval()
        self.root=self.path.parent;self.context=Path(self.manifest['context_path']).resolve()
        require(self.context.is_file(),'LIVE_EXISTING_CONTEXT_JOURNAL_REQUIRED')
        self._context=ContextVar('aiu06_paid_case',default=None);self._lock=threading.RLock()
        self.metadata_gets=0;self.posts=0;self.expires=None;self.monotonic_end=None;self._approved_sha=self.manifest_sha

    def _schema(self):
        m=self.manifest
        serial=m.get('schema')=='aiu06-paid-grant-v2-serial'
        require(m.get('schema') in ('aiu06-paid-grant-v1','aiu06-paid-grant-v2-serial') and m.get('scope')=='AIU06_STAGING_ONLY','LIVE_MANIFEST_SCOPE_INVALID')
        require(re.fullmatch('[a-z0-9-]{1,32}',m.get('run_id','')) is not None,'LIVE_RUN_ID_INVALID')
        root=(PAID_ROOT/m['run_id']).resolve()
        require(self.path==root/'manifest.json' and root.is_relative_to(PAID_ROOT.resolve()),'LIVE_PRIVATE_ROOT_INVALID')
        require(Path(m['ledger_path']).resolve()==LEDGER.resolve(),'LIVE_SHARED_LEDGER_REQUIRED')
        require(Path(m['context_path']).resolve()==root/'context.sqlite','LIVE_CONTEXT_PATH_INVALID')
        require(m.get('model')==MODEL and m.get('endpoint')==ENDPOINT,'LIVE_PROVIDER_CHANGED')
        require(type(m.get('max_calls')) is int and m['max_calls']==self.MAX_CALLS and amount(m.get('max_usd'))==self.MAX_USD and
            type(m.get('max_metadata_gets')) is int and m['max_metadata_gets']==self.MAX_METADATA and
            type(m.get('window_seconds')) is int and m['window_seconds']==(self.SERIAL_WINDOW if serial else self.WINDOW),'LIVE_LIMITS_INVALID')
        require(set(m['files'])==ROLES and set(m['runtime_receipts'])==({'ai','web'} if serial else {'ai','web','bge'}),'LIVE_PIN_COVERAGE_INVALID')
        if serial:
            from .serial_identity import identity
            require(m.get('bge_identity')==identity(),'LIVE_SERIAL_IDENTITY_REQUIRED')
            require(m.get('timing')==dict(ai_whole_seconds=420,web_whole_seconds=435,web_http_seconds=430,
                context_lease_seconds=480,web_lease_seconds=480,bge_score_seconds=40),'LIVE_SERIAL_TIMING_REQUIRED')
            permit=Path(m.get('serial_model_permit','')).resolve()
            require(permit.is_relative_to((AI/'tmp/aiu-staging/aiu06/serial/product').resolve()) and permit.name=='approval.json','LIVE_SERIAL_MODEL_PERMIT_ROOT')
        require(isinstance(m.get('source_pins'),dict) and set(m['source_pins'])=={p.relative_to(PRODUCT).as_posix() for p in runtime_sources()},'LIVE_SOURCE_SET_INVALID')
        for path,value in m['source_pins'].items():
            require((PRODUCT/path).resolve().is_relative_to(PRODUCT.resolve()) and re.fullmatch('[a-f0-9]{64}',value) is not None,'LIVE_SOURCE_PIN_INVALID')
        require(self.approval_path==root/'approval.json','LIVE_APPROVAL_PATH_INVALID')
        require(set(m['policy_hashes'])=={'policy','standing_policy'},'LIVE_POLICY_PINS_REQUIRED')
        isolated_callers(m)
        require(m['files']['legacy_reader']['sha256']==COMPATIBLE_READER_SHA and
            m['files']['legacy_entry']['sha256']==LEGACY_ENTRY_SHA,'LIVE_COMPATIBLE_READER_REQUIRED')
        require(isinstance(m['baseline_reservations'],list) and len(set(m['baseline_reservations']))==len(m['baseline_reservations']),'LIVE_BASELINE_INVALID')
        require(isinstance(m['cases'],list) and len(m['cases'])==3,'LIVE_CASE_PLAN_INVALID')
        require([c['phases'] for c in m['cases']]==[['extraction','verifier'],['extraction','verifier'],['verifier']],'LIVE_CASE_PLAN_INVALID')
        ids=[]
        for case in m['cases']:
            require(str(UUID(case['turn_id']))==case['turn_id'] and re.fullmatch('[a-f0-9]{64}',case['message_sha256']) is not None,'LIVE_CASE_IDENTITY_INVALID')
            require(case['modes']==['FIXED_VND','USD_DERIVED'],'LIVE_CASE_MODES_INVALID');ids.append(case['turn_id'])
        require(len(set(ids))==3,'LIVE_CASE_IDENTITY_INVALID')

    def _approval(self):
        receipt=read(self.approval_path)
        require(receipt.get('approved') is True and receipt.get('scope')=='AIU06_PAID_SMOKE' and
            receipt.get('manifest_sha256')==self.manifest_sha,'LIVE_EXACT_APPROVAL_REQUIRED')
        return receipt

    def __call__(self):
        # Previously approved cleanup stays available after expiry/revocation.
        # reserve/dispatch/HTTP have additional mandatory active checks below.
        require(self._approved_sha==self.manifest_sha and Path(self.manifest['ledger_path']).resolve()==LEDGER.resolve(),'LIVE_CLEANUP_AUTHORITY_INVALID')

    def activate(self):
        receipt=self._approval();now=self.clock()
        approved=datetime.fromisoformat(receipt['approved_at_utc'].replace('Z','+00:00'))
        require(timedelta(0)<=now-approved<=timedelta(minutes=10),'LIVE_APPROVAL_ACTIVATION_EXPIRED')
        self.evidence.verify(need_web=False)
        marker=self.root/'activation.json'
        self.expires=now+timedelta(seconds=self.window_seconds)
        self.monotonic_end=time.monotonic()+self.window_seconds
        with marker.open('x',encoding='utf-8') as stream:json.dump(dict(manifest_sha256=self.manifest_sha,pid=os.getpid(),activated_at=now.isoformat(),expires_at=self.expires.isoformat()),stream)

    def _active(self,*,need_web=True):
        self._window()
        self.evidence.verify(need_web=need_web)

    def _window(self):
        self();self._approval()
        require(self.expires is not None and self.clock()<self.expires and self.monotonic_end is not None and time.monotonic()<self.monotonic_end,'LIVE_WINDOW_CLOSED')
        require(sha(self.path)==self.manifest_sha,'LIVE_MANIFEST_CHANGED')

    @contextmanager
    def startup_metadata(self):
        require(self._context.get() is None,'LIVE_SCOPE_ALREADY_ACTIVE')
        token=self._context.set(dict(kind='startup',phase=None))
        try:yield
        finally:self._context.reset(token)

    def authorize_turn(self,binding,sid,tid,message,modes,phases):
        self._active()
        case=next((c for c in self.manifest['cases'] if c['turn_id']==tid),None)
        require(case is not None and hashlib.sha256(message.encode()).hexdigest()==case['message_sha256'] and
            sorted(modes)==case['modes'] and list(phases)==case['phases'],'LIVE_CASE_NOT_APPROVED')
        arm=read(self.root/'owner.json')
        require(arm['manifest_sha256']==self.manifest_sha and arm['owner_sha256']==hashlib.sha256(binding.owner_boundary.encode()).hexdigest() and
            arm['sid_sha256']==hashlib.sha256(sid.encode()).hexdigest() and arm['security_revision']==binding.security_revision,'LIVE_OWNER_NOT_ARMED')
        with closing(sqlite3.connect(self.context.as_uri()+'?mode=ro',uri=True,timeout=3)) as db:
            rows=db.execute('SELECT sid,state FROM turns WHERE tid=?',(tid,)).fetchall()
        require(rows==[(sid,'CLAIMED')],'LIVE_CASE_ALREADY_USED_OR_UNCLAIMED')
        self._context.set(dict(kind='turn',case=case,sid=sid,ids={},posted=set(),rid=None))

    def clear_turn(self):self._context.set(None)

    def prepare_spend(self):self._active()

    def _turn(self):
        # Called under BEGIN IMMEDIATE: no HTTP, model work or large file reads.
        self._window();state=self._context.get()
        require(state is not None and state['kind']=='turn','LIVE_TURN_SCOPE_REQUIRED')
        return state

    def _usage(self,db):
        path=Path(db.execute('PRAGMA database_list').fetchone()[2]).resolve()
        require(path==LEDGER.resolve(),'LIVE_LEDGER_CONNECTION_CHANGED')
        for table,expected in self.manifest['policy_hashes'].items():
            rows=db.execute('SELECT * FROM '+table+' ORDER BY id').fetchall()
            require(hashlib.sha256(json.dumps(rows,default=str,separators=(',',':')).encode()).hexdigest()==expected,'LIVE_STANDING_POLICY_CHANGED')
        rows=db.execute('SELECT r.id,r.phase,r.bound_usd,r.state,c.state,c.actual_cost_usd FROM aiu04_reservations r LEFT JOIN calls c ON c.request_id=r.call_id').fetchall()
        baseline=set(self.manifest['baseline_reservations']);require(baseline<={r[0] for r in rows},'LIVE_BASELINE_ROWS_LOST')
        count=0;liability=Decimal(0)
        for rid,phase,bound,state,call_state,cost in rows:
            if rid in baseline or state=='RELEASED':continue
            require(phase in BOUNDS and amount(bound)==BOUNDS[phase],'LIVE_RESERVATION_INVALID')
            if state=='RESERVED':require(rid in self._context.get()['ids'].values(),'LIVE_UNRESOLVED_CALL_BLOCKED')
            require(call_state!='UNKNOWN','LIVE_UNRESOLVED_CALL_BLOCKED')
            if call_state=='CLAIMED':require(rid in self._context.get()['ids'].values(),'LIVE_UNRESOLVED_CALL_BLOCKED')
            if call_state=='COMPLETED':require(cost is not None and amount(cost)<=amount(bound),'LIVE_ACCOUNTING_UNSAFE')
            count+=1;liability+=amount(cost) if call_state=='COMPLETED' and cost is not None else amount(bound)
        return count,liability

    def authorize_reserve(self,db,specs,summary):
        state=self._turn();phases=state['case']['phases']
        require(amount(summary['unresolved_reserved_usd'])==0,'LIVE_LEDGER_DRAIN_REQUIRED')
        require(amount(summary['branch_reserved_usd'])==0,'LIVE_LEDGER_DRAIN_REQUIRED')
        require([s.phase for s in specs]==phases and not state['ids'],'LIVE_RESERVATION_PLAN_CHANGED')
        require(all(s.output_tokens==CEILINGS[s.phase] and s.input_bytes==INPUT_BYTES[s.phase] and amount(s.synthetic_bound)==BOUNDS[s.phase] for s in specs),'LIVE_CALL_BOUNDS_CHANGED')
        count,liability=self._usage(db)
        require(count+len(specs)<=self.MAX_CALLS and liability+sum((BOUNDS[p] for p in phases),Decimal(0))<=self.MAX_USD,'LIVE_GRANT_CAP_EXHAUSTED')

    def bind_reservation(self,db,branch,ids):
        state=self._turn();require(set(ids)==set(state['case']['phases']),'LIVE_RESERVATION_BINDING_INVALID')
        state['ids']=dict(ids);state['branch']=branch

    def authorize_dispatch(self,db,rid,summary):
        state=self._turn();require(rid in state['ids'].values(),'LIVE_DISPATCH_OUTSIDE_CASE')
        require(amount(summary['unresolved_reserved_usd'])==0,'LIVE_LEDGER_DRAIN_REQUIRED')
        count,liability=self._usage(db)
        require(count<=self.MAX_CALLS and liability<=self.MAX_USD,'LIVE_GRANT_CAP_EXHAUSTED')
        state['rid']=rid

    def before_http(self,method,path,body):
        state=self._context.get();require(state is not None,'LIVE_HTTP_SCOPE_REQUIRED')
        self._active(need_web=state['kind']=='turn')
        with self._lock:
            if method=='GET':
                require(path in ('/key','/models/'+MODEL+'/endpoints') and body is None and self.metadata_gets<self.MAX_METADATA,'LIVE_METADATA_SCOPE_EXHAUSTED')
                self.metadata_gets+=1;return
            require(method=='POST' and path=='/chat/completions' and state['kind']=='turn','LIVE_HTTP_NOT_APPROVED')
            phase=next((p for p,n in CEILINGS.items() if n==body.get('max_tokens')),None)
            require(phase in state['case']['phases'] and phase not in state['posted'] and self.posts<self.MAX_CALLS,'LIVE_POST_NOT_APPROVED')
            require(body.get('model')==MODEL and body.get('reasoning')=={'enabled':False} and
                body['provider'].get('only')==[ENDPOINT] and body['provider'].get('order')==[ENDPOINT] and
                body['provider'].get('allow_fallbacks') is False and body['provider'].get('require_parameters') is True and
                body['provider'].get('data_collection')=='deny','LIVE_PROVIDER_BODY_CHANGED')
            prices=body['provider'].get('max_price',{})
            require(set(prices)=={'prompt','completion','request','image'} and
                Decimal(str(prices['prompt']))==PRICES[0]*1000000 and Decimal(str(prices['completion']))==PRICES[1]*1000000 and
                prices['request']==prices['image']==0,'LIVE_PRICE_CAP_CHANGED')
            from aiu04.verifier import strict_json
            payload=strict_json(body['messages'][-1]['content'])
            require(hashlib.sha256(payload['latest_user_message'].encode()).hexdigest()==state['case']['message_sha256'],'LIVE_PROVIDER_MESSAGE_CHANGED')
            require(state['rid']==state['ids'].get(phase),'LIVE_HTTP_DISPATCH_FENCE')
            with closing(sqlite3.connect(LEDGER.as_uri()+'?mode=ro',uri=True,timeout=3)) as db:
                row=db.execute('SELECT state,phase FROM aiu04_reservations WHERE id=?',(state['rid'],)).fetchone()
            require(row==('DISPATCHED',phase),'LIVE_HTTP_DISPATCH_FENCE')
            require(self.evidence.budget is not None and amount(self.evidence.budget.summary()['unresolved_reserved_usd'])==BOUNDS[phase],'LIVE_LEDGER_DRAIN_REQUIRED')
            state['posted'].add(phase);self.posts+=1

    def local_admission(self):
        try:
            self._active(need_web=False)
            return dict(available=True,code='READY')
        except Exception:return dict(available=False,code='LIVE_GRANT_NOT_READY')
