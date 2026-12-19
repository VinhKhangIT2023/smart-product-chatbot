"""Separate fixed-smoke rollback authority; never reuses a legacy or AIU06 grant."""
from datetime import datetime,timedelta,timezone
from functools import wraps
import hashlib
import json
import os
from pathlib import Path
import re
import threading
import time

from aiu06 import authorization as auth
from .session_policy import require
from .deployment import Deployment

ROOT=auth.AI/'tmp/aiu07/private/rollback'
RESOURCE_PROFILE=dict(start_available_bytes=5_000_000_000, host_floor_bytes=1024**3,
                      process_cap_bytes=3*1024**3, verification_controller_cap_bytes=512*1024**2,
                      lifecycle='verify-exit-serve-v1')
CAPS=dict(window_seconds=1800,minilm_starts=2,turns=1,posts=2,usd='0.024',metadata_gets=8)


class LegacyAuthority:
    def __init__(self,path):
        from .authorization import runtime_sources
        from uuid import UUID
        self.path=Path(path).resolve();self.m=auth.read(self.path);self.sha=auth.sha(self.path)
        m=self.m
        require(re.fullmatch('[a-z0-9-]{1,32}',m.get('run_id','')) and
                self.path==(ROOT/m['run_id']/'manifest.json').resolve(),'ROLLBACK_PACKET_ROOT')
        require(set(m)=={'schema','run_id','deployment','source_pins','legacy_pins','catalog','message_sha256','caps','resources'}
                and m['schema']=='aiu07-legacy-rollback-smoke-v2' and m['deployment'] in Deployment.__members__
                and m['caps']==CAPS and m['resources']==RESOURCE_PROFILE,
                'ROLLBACK_PACKET_SCOPE')
        require(str(UUID(m['catalog']['version']))==m['catalog']['version'] and
                set(m['catalog'])=={'version','attempt','proof_sha256'} and
                re.fullmatch('[a-f0-9]{64}',m['message_sha256']),'ROLLBACK_FIXED_SMOKE_REQUIRED')
        self.sources=runtime_sources()
        self.approval=self.path.with_name('approval.json');a=auth.read(self.approval)
        require(a.get('approved') is True and a.get('scope')=='AIU07_LEGACY_ROLLBACK_SMOKE'
                and a.get('manifest_sha256')==self.sha,'ROLLBACK_EXACT_APPROVAL_REQUIRED')
        approved=datetime.fromisoformat(a['approved_at_utc'])
        require(approved.tzinfo is not None and timedelta(0)<=datetime.now(timezone.utc)-approved<=timedelta(minutes=10),
                'ROLLBACK_APPROVAL_STALE')
        self.approval_sha=auth.sha(self.approval)
        self.root=self.path.parent;self.active=False;self.attempted=False;self.posts=0;self.metadata=0
        self.lock=threading.RLock();self.deadline=time.monotonic()+1800
        self.until=datetime.now(timezone.utc)+timedelta(seconds=1800)
        self.verify_sources()
        require(auth.sha(auth.AI/'System_ChatBox/src/standing_budget.py')==auth.COMPATIBLE_READER_SHA and
                auth.sha(auth.AI/'System_ChatBox/src/conservative_accounting.py')==auth.CONSERVATIVE_HELPER_SHA,
                'ROLLBACK_COMPATIBLE_ACCOUNTING_READER_REQUIRED')
        with (self.root/'activation.json').open('x',encoding='utf-8') as f:
            json.dump(dict(pid=os.getpid(),created_us=auth.process_time(os.getpid()),manifest_sha256=self.sha,
                           expires_at=self.until.isoformat()),f)
            f.flush();os.fsync(f.fileno())

    def verify_sources(self):
        require(self.m['source_pins']=={p.relative_to(auth.PRODUCT).as_posix():auth.sha(p) for p in self.sources},
                'ROLLBACK_SOURCE_CHANGED')
        base=auth.AI/'System_ChatBox'
        actual={p.relative_to(base).as_posix():auth.sha(p) for p in list((base/'src').rglob('*.py'))+
                list((base/'scripts').glob('*.py'))+[base/'main.py']}
        require(actual==self.m['legacy_pins'],'ROLLBACK_LEGACY_SOURCE_CHANGED')

    def guard(self):
        require(not (self.root/'stop.request').exists(),'ROLLBACK_OPERATOR_STOP')
        require(time.monotonic()<self.deadline and datetime.now(timezone.utc)<self.until,'ROLLBACK_WINDOW_CLOSED')
        require(auth.sha(self.path)==self.sha and auth.sha(self.approval)==self.approval_sha,
                'ROLLBACK_AUTHORITY_CHANGED')
        self.verify_sources()

    def claim_minilm(self, phase):
        """Two exclusive loads; the verifier must exit before serving loads."""
        with self.lock:
            self.guard()
            require(phase in ('verify','serve'), 'ROLLBACK_MODEL_PHASE')
            if phase=='serve':
                witness=auth.read(self.root/'verification.json')
                require(witness.get('manifest_sha256')==self.sha and witness.get('reaped') is True
                        and witness.get('verification_complete') is True and type(witness.get('exit_code')) is int
                        and re.fullmatch('[a-f0-9]{64}',witness.get('completion_sha256','')),
                        'ROLLBACK_VERIFIER_NOT_REAPED')
            path=self.root/('minilm-'+phase+'.json')
            with path.open('x',encoding='utf-8') as f:
                json.dump(dict(manifest_sha256=self.sha,controller_pid=os.getpid(),
                               controller_created_us=auth.process_time(os.getpid()),phase=phase),f)
                f.flush();os.fsync(f.fileno())
            return str(path)

    def wrap_execute(self,execute):
        @wraps(execute)
        def guarded(value):
            with self.lock:
                self.guard()
                require(not self.attempted and value['session_id'] is None and
                        value['catalog_version']==self.m['catalog']['version'] and
                        hashlib.sha256(value['message'].encode()).hexdigest()==self.m['message_sha256'],
                        'ROLLBACK_FIXED_SMOKE_SCOPE')
                self.attempted=True;self.active=True
                with (self.root/'attempt.json').open('x',encoding='utf-8') as f:
                    json.dump(dict(message_sha256=self.m['message_sha256']),f)
                try:return execute(value)
                finally:self.active=False
        return guarded

    def http(self,request):
        with self.lock:
            self.guard()
            url=str(request.url)
            if request.method=='GET':
                require(url in ('https://openrouter.ai/api/v1/key',
                                'https://openrouter.ai/api/v1/models/qwen/qwen3.8-27b/endpoints') and
                        self.metadata<8 and (self.active or self.metadata<2 and not self.attempted),
                        'ROLLBACK_METADATA_CAP')
                self.metadata+=1
            else:
                require(self.active and request.method=='POST' and url=='https://openrouter.ai/api/v1/chat/completions'
                        and self.posts<2,'ROLLBACK_POST_SCOPE')
                body=json.loads(request.content)
                require(body['model']=='qwen/qwen3.8-27b' and type(body['max_tokens']) is int and
                        1<=body['max_tokens']<=600,'ROLLBACK_POST_BODY')
                self.posts+=1
            # Record only admission counts. Failed/UNKNOWN calls are never replayed.
            with (self.root/f'http-{self.metadata}-{self.posts}.json').open('x',encoding='utf-8') as f:
                json.dump(dict(method=request.method,metadata=self.metadata,posts=self.posts),f)


def verify_model_case(path, generation, proof_sha):
    """Child admission, before model imports; no key is passed to this child."""
    from .authorization import runtime_sources
    from .deployment import Deployment
    path=Path(path).resolve()
    require(path.parent.parent==ROOT.resolve() and path.name=='minilm-verify.json', 'ROLLBACK_MODEL_CASE_ROOT')
    root=path.parent;m=auth.read(root/'manifest.json');digest=auth.sha(root/'manifest.json')
    require(not (root/'stop.request').exists(),'ROLLBACK_OPERATOR_STOP')
    approval=auth.read(root/'approval.json');activation=auth.read(root/'activation.json');case=auth.read(path)
    require(m['schema']=='aiu07-legacy-rollback-smoke-v2' and m['deployment'] in Deployment.__members__
            and m['caps']==CAPS and m['resources']==RESOURCE_PROFILE
            and (generation,proof_sha)==(m['catalog']['version'],m['catalog']['proof_sha256']),
            'ROLLBACK_MODEL_CASE_SCOPE')
    require(approval.get('approved') is True and approval.get('scope')=='AIU07_LEGACY_ROLLBACK_SMOKE'
            and approval.get('manifest_sha256')==digest==activation['manifest_sha256']==case['manifest_sha256'],
            'ROLLBACK_MODEL_CASE_APPROVAL')
    require(case['phase']=='verify' and case['controller_pid']==activation['pid']==os.getppid()
            and case['controller_created_us']==activation['created_us']==auth.process_time(os.getppid()),
            'ROLLBACK_MODEL_CASE_PARENT')
    until=datetime.fromisoformat(activation['expires_at'])
    require(until.tzinfo is not None and datetime.now(timezone.utc)<until<=datetime.now(timezone.utc)+timedelta(seconds=1800),
            'ROLLBACK_WINDOW_CLOSED')
    require(m['source_pins']=={p.relative_to(auth.PRODUCT).as_posix():auth.sha(p) for p in runtime_sources()},
            'ROLLBACK_SOURCE_CHANGED')
    base=auth.AI/'System_ChatBox'
    require(m['legacy_pins']=={p.relative_to(base).as_posix():auth.sha(p) for p in
            list((base/'src').rglob('*.py'))+list((base/'scripts').glob('*.py'))+[base/'main.py']},
            'ROLLBACK_LEGACY_SOURCE_CHANGED')
    with path.with_suffix('.consumed').open('x',encoding='utf-8') as f:
        json.dump(dict(pid=os.getpid(),case_sha256=auth.sha(path)),f)
    return until,Deployment[m['deployment']]
