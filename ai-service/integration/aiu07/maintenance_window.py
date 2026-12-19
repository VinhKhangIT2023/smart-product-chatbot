"""Finite one-use FRESH or explicit REUSE_ONLY authority; imports grant nothing."""
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import re
import threading
import time

from aiu06 import authorization as auth
from aiu06.serial_runtime import require
from .deployment import Deployment

ROOT = auth.AI/'tmp/aiu07/private/maintenance'
CAPS = {'minilm': 2, 'bge': 1}


def build_operation(manifest):
    schema=manifest.get('schema')
    require(schema in ('aiu07-fresh-maintenance-v1','aiu07-reuse-maintenance-v1'),
            'MAINTENANCE_PACKET_SCOPE')
    return 'build-reuse' if schema=='aiu07-reuse-maintenance-v1' else 'build-fresh'


def maintenance_scope(manifest):
    return 'AIU07_REUSE_ONLY_MAINTENANCE' if build_operation(manifest)=='build-reuse' else 'AIU07_FRESH_MAINTENANCE'


def load_packet(path):
    from .authorization import runtime_sources
    path = Path(path).resolve()
    m = auth.read(path)
    require(re.fullmatch('[a-z0-9-]{1,32}',m.get('run_id','')) and
            path == (ROOT/m['run_id']/'manifest.json').resolve(), 'MAINTENANCE_PACKET_ROOT')
    fields={'schema','run_id','deployment','source_pins','parent','successor','window_seconds','caps'}
    reuse=m.get('schema')=='aiu07-reuse-maintenance-v1'
    require(set(m)==fields|({'retry'} if reuse else set())
            and m['schema'] in ('aiu07-fresh-maintenance-v1','aiu07-reuse-maintenance-v1') and m['deployment'] in Deployment.__members__
            and type(m['window_seconds']) is int and m['window_seconds']==1800 and m['caps']==CAPS
            and all(type(v) is int for v in m['caps'].values()), 'MAINTENANCE_PACKET_SCOPE')
    from uuid import UUID
    if reuse:
        require(type(m['retry']) is dict and set(m['retry'])=={'failed_attempt','attempts'}
                and type(m['retry']['attempts']) is int and m['retry']['attempts']==1
                and str(UUID(m['retry']['failed_attempt']))==m['retry']['failed_attempt'],
                'MAINTENANCE_RETRY_PIN_REQUIRED')
    require(str(UUID(m['parent']['version']))==m['parent']['version'] and
            str(UUID(m['successor']))==m['successor'] and m['successor']!=m['parent']['version']
            and set(m['parent'])=={'version','proof_sha256'} and
            re.fullmatch('[a-f0-9]{64}',m['parent']['proof_sha256']), 'MAINTENANCE_CATALOG_SCOPE')
    require(m['source_pins']=={p.relative_to(auth.PRODUCT).as_posix():auth.sha(p) for p in runtime_sources()},
            'MAINTENANCE_SOURCE_CHANGED')
    a=auth.read(path.with_name('approval.json'))
    require(a.get('approved') is True and a.get('scope')==maintenance_scope(m)
            and a.get('manifest_sha256')==auth.sha(path), 'MAINTENANCE_EXACT_APPROVAL_REQUIRED')
    if m['deployment']=='DEMO':
        from .task_memory import check
        check(a,path.parent)
    return path,m


class MaintenanceWindow:
    def __init__(self,path):
        self.path,self.manifest=load_packet(path)
        self.root=self.path.parent
        self.sha=auth.sha(self.path)
        self.approval_sha=auth.sha(self.root/'approval.json')
        self.started=datetime.now(timezone.utc)
        approved=datetime.fromisoformat(auth.read(self.root/'approval.json')['approved_at_utc'])
        require(approved.tzinfo is not None and timedelta(0)<=self.started-approved<=timedelta(minutes=10),
                'MAINTENANCE_APPROVAL_STALE')
        self.until=self.started+timedelta(seconds=1800)
        self.deadline=time.monotonic()+1800
        self.claims={}
        self.counts=dict(minilm=0,bge=0)
        self.lock=threading.RLock()
        self.activation=self.root/'activation.json'
        with self.activation.open('x',encoding='utf-8') as f:
            json.dump(dict(manifest_sha256=self.sha,pid=os.getpid(),created_us=auth.process_time(os.getpid()),
                           started=self.started.isoformat(),until=self.until.isoformat()),f)
            f.flush();os.fsync(f.fileno())
        self.activation_sha=auth.sha(self.activation)

    def guard(self):
        require(not (self.root/'stop.request').exists(),'MAINTENANCE_OPERATOR_STOP')
        require(time.monotonic()<self.deadline and datetime.now(timezone.utc)<self.until,
                'MAINTENANCE_WINDOW_CLOSED')
        require(auth.sha(self.path)==self.sha and auth.sha(self.root/'approval.json')==self.approval_sha
                and auth.sha(self.activation)==self.activation_sha and
                set(self.root.glob('case-*.json'))==set(self.claims) and
                all(auth.sha(p)==s for p,s in self.claims.items()), 'MAINTENANCE_AUTHORITY_CHANGED')
        load_packet(self.path)

    def claim_phase(self,phase,operation,generation,proof_sha256=None):
        from uuid import uuid4
        with self.lock:
            self.guard()
            require(phase in CAPS and self.counts[phase]<CAPS[phase], 'MAINTENANCE_MODEL_CAP')
            expected={'verify-parent':('minilm',self.manifest['parent']['version'],1),
                      build_operation(self.manifest):('minilm',self.manifest['successor'],2),
                      'attest':('bge',self.manifest['successor'],1)}
            require(operation in expected and expected[operation]==(phase,generation,self.counts[phase]+1),
                    'MAINTENANCE_PHASE_ORDER')
            require((operation=='verify-parent' and proof_sha256==self.manifest['parent']['proof_sha256'])
                    or operation!='verify-parent', 'MAINTENANCE_PARENT_CHANGED')
            # BGE only follows the second CPU phase; the caller confirms its reap.
            require(operation!='attest' or self.counts['minilm']==2,'MAINTENANCE_PHASE_ORDER')
            self.counts[phase]+=1
            p=self.root/('case-'+uuid4().hex+'.json')
            with p.open('x',encoding='utf-8') as f:
                json.dump(dict(manifest_sha256=self.sha,pid=os.getpid(),phase=phase,
                               operation=operation,generation=generation,proof_sha256=proof_sha256,
                               ordinal=self.counts[phase]),f)
                f.flush();os.fsync(f.fileno())
            self.claims[p]=auth.sha(p)
            return str(p)


def verify_case(path,phase,operation,generation,proof_sha256):
    path=Path(path).resolve()
    require(path.parent.parent==ROOT.resolve() and re.fullmatch('case-[a-f0-9]{32}[.]json',path.name),
            'MAINTENANCE_CASE_ROOT')
    manifest,m=load_packet(path.with_name('manifest.json'))
    require(not path.with_name('stop.request').exists(),'MAINTENANCE_OPERATOR_STOP')
    a=auth.read(path.with_name('activation.json'));c=auth.read(path)
    start,end=map(datetime.fromisoformat,(a['started'],a['until']))
    require(start.tzinfo is not None and end.tzinfo is not None and
            (end-start).total_seconds()==1800 and start<=datetime.now(timezone.utc)<end and
            c['manifest_sha256']==a['manifest_sha256']==auth.sha(manifest) and
            c['pid']==a['pid']==os.getppid() and auth.process_time(a['pid'])==a['created_us'] and
            (c['phase'],c['operation'],c['generation'],c['proof_sha256'])==
            (phase,operation,generation,proof_sha256), 'MAINTENANCE_CASE_BINDING')
    expected={'verify-parent':('minilm',m['parent']['version'],1),
              build_operation(m):('minilm',m['successor'],2),'attest':('bge',m['successor'],1)}
    require(expected.get(operation)==(phase,generation,c['ordinal']), 'MAINTENANCE_PHASE_ORDER')
    with path.with_suffix('.claimed').open('x',encoding='utf-8') as f:
        json.dump(dict(pid=os.getpid(),phase=phase,operation=operation),f)
        f.flush();os.fsync(f.fileno())
    return end,Deployment[m['deployment']]
