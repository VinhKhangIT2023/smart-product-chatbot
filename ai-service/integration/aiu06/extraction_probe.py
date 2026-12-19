"""Small, explicitly scoped extraction diagnostic. No local models or web app.

This is not a BGE/live-engine capability. Product HTTP only accepts the exact
LiveGrant class; this separate grant permits one extraction and no verifier.
"""
from contextvars import ContextVar
from copy import deepcopy
from datetime import datetime,timezone
from decimal import Decimal
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import threading
from uuid import UUID
from .authorization import (AI,PRODUCT,PAID_ROOT,LEDGER,LiveGrant,require,read,sha,
    amount,process_time,iso_process_time,python_processes)
from aiu04.provider import MODEL,ENDPOINT

HEAVY_MODULES={'torch','transformers','sentence_transformers','numpy','chromadb','onnxruntime'}
PROCESS_LIMIT=256*1024**2
HOST_HEADROOM=512*1024**2

def source_paths():
    paths=set(p for p in (AI/'integration/aiu04').rglob('*.py'))
    paths.update((AI/'integration/aiu06/authorization.py',AI/'integration/aiu06/extraction_probe.py',
        AI/'integration/aiu03/vendor/size_normalization.py',AI/'scripts/aiu06_extraction_probe.py',AI/'scripts/aiu06_extraction_probe.ps1'))
    return paths

def resource_state():
    """Read native counters; import no model libraries and impose no 6GiB gate."""
    from ctypes import wintypes
    class Memory(ctypes.Structure):
        _fields_=[('length',wintypes.DWORD),('load',wintypes.DWORD)]+[(name,ctypes.c_ulonglong) for name in ('total','available','page_total','page_available','virtual_total','virtual_available','extended')]
    host=Memory();host.length=ctypes.sizeof(host)
    require(bool(ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(host))),'PROBE_RAM_QUERY_FAILED')
    class Counters(ctypes.Structure):
        _fields_=[('cb',wintypes.DWORD),('faults',wintypes.DWORD)]+[(name,ctypes.c_size_t) for name in ('peak_ws','ws','peak_paged','paged','peak_nonpaged','nonpaged','pagefile','peak_pagefile')]
    values=Counters();values.cb=ctypes.sizeof(values)
    current=ctypes.windll.kernel32.GetCurrentProcess;current.restype=wintypes.HANDLE
    memory=ctypes.windll.psapi.GetProcessMemoryInfo;memory.argtypes=(wintypes.HANDLE,ctypes.POINTER(Counters),wintypes.DWORD);memory.restype=wintypes.BOOL
    require(bool(memory(current(),ctypes.byref(values),values.cb)),'PROBE_PROCESS_MEMORY_UNAVAILABLE')
    return dict(available_bytes=host.available,working_set_bytes=values.ws,peak_working_set_bytes=values.peak_ws,peak_commit_bytes=values.peak_pagefile)

class ExtractionEvidence:
    def __init__(self,manifest):self.manifest=deepcopy(manifest);self.budget=None

    def verify(self,*,need_web):
        # Inherited argument distinguishes startup from a scoped turn. This
        # diagnostic intentionally has no web/BGE readiness representation.
        import sys
        m=self.manifest
        require(not HEAVY_MODULES & {name.split('.')[0] for name in sys.modules},'PROBE_HEAVY_MODULE_LOADED')
        state=resource_state()
        require(state['peak_working_set_bytes']<=PROCESS_LIMIT and state['peak_commit_bytes']<=PROCESS_LIMIT and state['available_bytes']>=HOST_HEADROOM,'PROBE_MEMORY_BUDGET_EXCEEDED')
        require({p.relative_to(PRODUCT).as_posix():sha(p) for p in source_paths()}==m['source_pins'],'PROBE_SOURCE_CHANGED')
        runner=read(m['runner_receipt'])
        require(runner['pid']==os.getpid() and process_time(runner['pid'])==runner['creation_us'],'PROBE_RUNNER_CHANGED')
        allowed={runner['pid'],runner['launcher_pid']}
        require(process_time(runner['launcher_pid'])==runner['launcher_creation_us'],'PROBE_RUNNER_CHANGED')
        for item in m['retained_python']:
            require(process_time(item['pid'])==iso_process_time(item['started_at_utc']) and sha(item['script'])==item['script_sha256'],'PROBE_CALLER_CHANGED');allowed.add(item['pid'])
        require(set(python_processes())==allowed,'PROBE_UNREVIEWED_PYTHON_CALLER')
        for row in m['legacy_files'].values():require(sha(row['path'])==row['sha256'],'PROBE_READER_CHANGED')
        current=read(AI/'tmp/catalog-service/dev-current.json')
        require(current['chat_mode']=='STANDING_B' and current['provider_enabled'] is True and
            {current['pid'],current['launcher_pid']} <= {row['pid'] for row in m['retained_python']},'PROBE_DEMO_RECEIPT_CHANGED')
        require(self.budget is not None,'PROBE_SHARED_BUDGET_REQUIRED')
        summary=self.budget.summary()
        require(not summary['unsafe_cost'] and not summary['paused'],'PROBE_LEDGER_UNSAFE')
        if not need_web:
            require(all(amount(summary[k])==0 for k in ('unresolved_reserved_usd','branch_reserved_usd','historical_outside_policy_usd')),'PROBE_LEDGER_DRAIN_REQUIRED')
            require(amount(summary['available_usd'])>=ExtractionGrant.MAX_USD and summary['claims']+1<=summary['max_requests'],'PROBE_STANDING_CAP_NOT_READY')

class ExtractionGrant(LiveGrant):
    MAX_CALLS=1
    MAX_USD=Decimal('.014')
    MAX_METADATA=4
    WINDOW=300

    def __init__(self,manifest_path,approval_path,evidence,*,clock=lambda:datetime.now(timezone.utc)):
        self.path=Path(manifest_path).resolve();self.approval_path=Path(approval_path).resolve();self.clock=clock
        self.manifest=read(self.path);self.manifest_sha=sha(self.path);self._schema()
        require(type(evidence) is ExtractionEvidence and evidence.manifest==self.manifest,'PROBE_CONCRETE_EVIDENCE_REQUIRED')
        self.evidence=evidence;self._approval();self.root=self.path.parent;self.context=Path(self.manifest['context_path']).resolve()
        require(self.context.is_file(),'LIVE_EXISTING_CONTEXT_JOURNAL_REQUIRED')
        self._context=ContextVar('aiu06_extraction_case',default=None);self._lock=threading.RLock()
        self.metadata_gets=0;self.posts=0;self.expires=None;self.monotonic_end=None;self._approved_sha=self.manifest_sha

    def _schema(self):
        m=self.manifest
        require(m.get('schema')=='aiu06-extraction-grant-v1' and m.get('scope')=='EXTRACTION_DIAGNOSTIC_ONLY','PROBE_SCOPE_INVALID')
        require(re.fullmatch('[a-z0-9-]{1,32}',m.get('run_id','')) is not None,'PROBE_RUN_ID_INVALID')
        root=(PAID_ROOT/m['run_id']).resolve()
        require(self.path==root/'manifest.json' and self.approval_path==root/'approval.json','PROBE_PRIVATE_ROOT_INVALID')
        require(Path(m['ledger_path']).resolve()==LEDGER.resolve() and Path(m['context_path']).resolve()==root/'context.sqlite' and Path(m['runner_receipt']).resolve()==root/'runner.json','PROBE_PATH_INVALID')
        require(m.get('model')==MODEL and m.get('endpoint')==ENDPOINT,'PROBE_PROVIDER_CHANGED')
        require(type(m.get('max_calls')) is int and m['max_calls']==1 and amount(m.get('max_usd'))==self.MAX_USD and type(m.get('max_metadata_gets')) is int and m['max_metadata_gets']==4 and type(m.get('window_seconds')) is int and m['window_seconds']==300,'PROBE_LIMITS_CHANGED')
        require(m.get('local_models')==[] and m.get('web') is False and m.get('full_e2e') is False,'PROBE_CANNOT_CLAIM_E2E')
        require(m.get('process_memory_limit_bytes')==PROCESS_LIMIT and m.get('host_headroom_bytes')==HOST_HEADROOM,'PROBE_RESOURCE_PROFILE_CHANGED')
        require(set(m['source_pins'])=={p.relative_to(PRODUCT).as_posix() for p in source_paths()},'PROBE_SOURCE_SET_INVALID')
        require(set(m['policy_hashes'])=={'policy','standing_policy'} and isinstance(m['baseline_reservations'],list) and len(set(m['baseline_reservations']))==len(m['baseline_reservations']),'PROBE_LEDGER_BASELINE_INVALID')
        require(set(m['legacy_files'])=={'reader','entry'},'PROBE_READER_PINS_REQUIRED')
        require(Path(m['legacy_files']['reader']['path']).resolve()==(AI/'System_ChatBox/src/standing_budget.py').resolve() and
            Path(m['legacy_files']['entry']['path']).resolve()==(AI/'System_ChatBox/scripts/run_catalog_service_local.py').resolve(),'PROBE_READER_PATH_INVALID')
        require(m['legacy_files']['reader']['sha256']=='4214f68514b5793f5f1ab9eff4c3772cc8836f695ce648768cc21ecfb885c0b5' and m['legacy_files']['entry']['sha256']=='b35bfffe0930175e7e1b69952a917db908f25efb827350ccd54763a6a0d4f04f','PROBE_READER_PINS_REQUIRED')
        require(isinstance(m['retained_python'],list) and len(m['retained_python'])==3,'PROBE_CALLER_INVENTORY_REQUIRED')
        require(isinstance(m['cases'],list) and len(m['cases'])==1,'PROBE_ONE_CASE_REQUIRED')
        case=m['cases'][0]
        require(str(UUID(case['turn_id']))==case['turn_id'] and re.fullmatch('[a-f0-9]{64}',case['message_sha256']) is not None and case['phases']==['extraction'] and case['modes']==['FIXED_VND','USD_DERIVED'],'PROBE_CASE_INVALID')

    def _approval(self):
        receipt=read(self.approval_path)
        require(receipt.get('approved') is True and receipt.get('scope')=='AIU06_EXTRACTION_PROBE' and receipt.get('manifest_sha256')==self.manifest_sha,'PROBE_EXACT_APPROVAL_REQUIRED')
        return receipt
