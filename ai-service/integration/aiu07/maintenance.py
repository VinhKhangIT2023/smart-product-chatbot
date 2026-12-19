"""One explicitly selected build under the existing lease, without an LLM client."""
import hashlib
import json
from pathlib import Path
import threading
import time
from uuid import uuid4

from aiu06.serial_identity import identity,canonical
from aiu06.serial_product import SerialArtifacts,artifact_path,files,ENTRY,SLOT
from aiu06.serial_runtime import PhaseProcess,capacity_slot,require
from .deployment import Deployment
from .maintenance_window import MaintenanceWindow,build_operation


class MaintenanceArtifacts(SerialArtifacts):
    def __init__(self,store,password,window):
        require(type(window) is MaintenanceWindow,'MAINTENANCE_CONCRETE_WINDOW_REQUIRED')
        self.deployment=Deployment[window.manifest['deployment']]
        self.store,self.password,self.window=store,password,window
        self.pin=identity();self.verified={};self.lock=threading.RLock()
        self.parent_verified=False;self.build_consumed=False

    def _phase(self,phase,operation,version,proof_sha,extra,call):
        root=self._root()/phase
        claim=self.window.claim_phase(phase,operation,version,proof_sha)
        startup=dict(extra,generation=version,proof_sha256=proof_sha,
                     maintenance_operation=operation,maintenance_case_path=claim)
        child=None
        try:
            child=PhaseProcess(ENTRY,phase,root,self.window.deadline,startup)
            return child.call(*call)
        except BaseException as exc:
            if child is None and getattr(exc,'owned_pid',None) is not None:
                with Path(str(SLOT)+'.blocked').open('x',encoding='utf-8') as f:
                    json.dump(dict(code='SERIAL_CLEANUP_INSPECTION_REQUIRED',pid=exc.owned_pid),f)
            raise
        finally:
            if child is not None:
                try:child.close()
                except BaseException:
                    marker=Path(str(SLOT)+'.blocked')
                    with marker.open('x',encoding='utf-8') as f:
                        json.dump(dict(code='SERIAL_CLEANUP_INSPECTION_REQUIRED',pid=child.pid),f)
                    raise

    def verify(self,version,attempt,body):
        self.window.guard()
        parent=self.window.manifest['parent']
        if version==parent['version']:
            require(hashlib.sha256(body).hexdigest()==parent['proof_sha256'], 'MAINTENANCE_PARENT_CHANGED')
            if not self.parent_verified:
                path=artifact_path(version,attempt,deployment=self.deployment);before=files(path)
                with capacity_slot(SLOT):
                    result=self._phase('minilm','verify-parent',version,parent['proof_sha256'],
                                       dict(password=self.password),('build_result',{}))
                require(result==dict(parent_verified=True,files=before) and files(path)==before,
                        'MAINTENANCE_PARENT_CHANGED')
                self.parent_files=before;self.parent_attempt=attempt;self.parent_verified=True
            require(files(artifact_path(version,attempt,deployment=self.deployment))==self.parent_files,
                    'MAINTENANCE_PARENT_CHANGED')
            return json.loads(body)
        require(version==self.window.manifest['successor'],'MAINTENANCE_SUCCESSOR_SCOPE')
        return super().verify(version,attempt,body)

    def _cpu_verify(self,*args):
        # New proof is accepted only after the CPU child fully verified its
        # base and BGE attestation below. No extra cold start is hidden here.
        raise RuntimeError('MAINTENANCE_NEW_PROOF_NOT_BUILT_THIS_WINDOW')

    def build(self,version,attempt,manifest,products):
        self.window.guard()
        require(self.parent_verified and not self.build_consumed and version==self.window.manifest['successor']
                and identity()==self.pin,'MAINTENANCE_BUILD_SCOPE')
        self.build_consumed=True  # A failure consumes this build, never retries.
        with self.lock,capacity_slot(SLOT):
            base=self._phase('minilm',build_operation(self.window.manifest),version,None,dict(password=self.password,attempt=attempt),
                             ('build_result',{}))
            base_body=base['base_body'].encode();proof=json.loads(base_body)
            require((proof['version'],proof['manifest_sha256'],proof['job_id'])==
                    (version,manifest.sha256,manifest.job_id),'SERIAL_BUILD_IDENTITY')
            require(base['ids'],'MAINTENANCE_NONEMPTY_CATALOG_REQUIRED')
            case=dict(query='coffee mug',ids=base['ids'],documents=base['documents'])
            case_sha=hashlib.sha256(json.dumps(case,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()).hexdigest()
            values=self._phase('bge','attest',version,case_sha,
                               dict(serial_grant_path='maintenance-authorized',serial_case_sha256=case_sha),
                               ('score',dict(case,timeout=40)))
        import math
        require(isinstance(values,list) and len(values)==len(base['ids']) and
                all(type(v) in (int,float) and math.isfinite(v) for v in values),'SERIAL_SCORE_INVALID')
        proof.update(proof_schema_version='catalog-proof-v3',
                     base_retrieval_proof_sha256=hashlib.sha256(base_body).hexdigest(),
                     reranker=dict(self.pin,ref=f'catalog:{version}/{attempt}/reranker',full_readback='PASS',
                         query=dict(outcome='PASS',ids=base['ids'],scores=[format(v,'.17g') for v in values],
                                    order=[base['ids'][i] for i in sorted(range(len(values)),key=lambda i:(-values[i],base['ids'][i]))])))
        path=artifact_path(version,attempt,deployment=self.deployment)
        require(files(path)==base['files'] and (path/'retrieval-proof.json').read_bytes()==base_body,
                'SERIAL_BUILD_FILES_CHANGED')
        with (path/'retrieval-proof-v3.json').open('xb') as f:f.write(canonical(proof))
        body=(path/'retrieval-proof-v3.json').read_bytes()
        self.verified[(version,attempt,hashlib.sha256(body).hexdigest())]=files(path)
        self.verify(version,attempt,body)
        return body
