"""Serial catalog attestation and per-turn composition; controller has no ML imports."""
from contextlib import contextmanager
from decimal import Decimal, InvalidOperation
import hashlib
import json
from pathlib import Path
import stat
import threading
import time
from uuid import uuid4
from .serial_identity import AI, canonical, identity, sha, PREPARED_LABEL, RETAINED_PROOFS
from .serial_runtime import require, serial_turn

STAGE=AI/'tmp/aiu-staging/aiu06'
ARTIFACTS=AI/'tmp/aiu-staging/aiu03/artifacts'
ENTRY=AI/'scripts/aiu06_serial_phase.py'
SLOT=STAGE/'serial/capacity.lock'


def artifact_path(version,attempt,*,deployment=None):
    # Same layout as the frozen catalog writer; UUIDs prevent path traversal.
    from uuid import UUID
    require(str(UUID(version))==version and str(UUID(attempt))==attempt,'SERIAL_ARTIFACT_ID')
    if deployment is not None:
        from aiu07.deployment import Deployment
        require(type(deployment) is Deployment,'SESSION_DEPLOYMENT_INVALID')
    return (ARTIFACTS if deployment is None else deployment.artifact_root)/version/attempt


def files(path):
    result={}
    for item in sorted(Path(path).rglob('*')):
        require(not item.is_symlink() and not getattr(item.lstat(),'st_file_attributes',0)&stat.FILE_ATTRIBUTE_REPARSE_POINT,
            'SERIAL_ARTIFACT_LINK')
        if item.is_file():
            require(not item.name.endswith(('-wal','-shm','-journal')),'SERIAL_ARTIFACT_NOT_FROZEN')
            result[item.relative_to(path).as_posix()]=sha(item)
    require(bool(result),'SERIAL_ARTIFACT_MISSING')
    return result


class SerialArtifacts:
    def __init__(self,store,password,window,*,deployment=None):
        if deployment is not None:
            from aiu07.deployment import Deployment
            from aiu07.model_window import SessionModelWindow
            require(type(deployment) is Deployment and type(window) is SessionModelWindow and
                window.grant.manifest['deployment']==deployment.name,'SESSION_DEPLOYMENT_WINDOW_REQUIRED')
        self.deployment=deployment
        self.store,self.password,self.window=store,password,window
        self.pin=identity()
        self.verified={}
        self.lock=threading.RLock()

    def _root(self):
        return (STAGE if self.deployment is None else self.deployment.work_root)/'serial'/('p'+uuid4().hex[:8])

    def _cpu_verify(self,version,body,publication):
        with serial_turn(ENTRY,self._root(),time.monotonic()+420,
                dict(password=self.password,generation=version,proof_sha256=hashlib.sha256(body).hexdigest(),publication=publication),
                slot=SLOT,authorize_minilm=self.window if self.deployment is not None else None) as turn:
            turn.retrieval('stats',{})

    def build(self,version,attempt,manifest,products):
        # Chat-window authority cannot build/publish a catalog. Maintenance is
        # a separate packet and must not reuse this model window.
        require(self.deployment is None,'SESSION_CATALOG_MAINTENANCE_REQUIRED')
        require(identity()==self.pin,'SERIAL_SOURCE_CHANGED')
        with self.lock,serial_turn(ENTRY,self._root(),time.monotonic()+420,
                dict(password=self.password,generation=version,attempt=attempt,prepared_label=PREPARED_LABEL),
                slot=SLOT,authorize_bge=self.window) as turn:
            base=turn.retrieval('build_result',{})
            base_body=base['base_body'].encode()
            proof=json.loads(base_body)
            require((proof['version'],proof['manifest_sha256'],proof['job_id'])==(version,manifest.sha256,manifest.job_id),
                'SERIAL_BUILD_IDENTITY')
            values=turn.score_values('coffee mug',base['ids'],base['documents']) if base['ids'] else []
        # No model remains when the new attestation is written or SQL marks READY.
        proof.update(proof_schema_version='catalog-proof-v3',base_retrieval_proof_sha256=hashlib.sha256(base_body).hexdigest(),
            reranker=dict(self.pin,ref=f'catalog:{version}/{attempt}/reranker',full_readback='PASS',
                query=dict(outcome='PASS' if values else 'EMPTY',ids=base['ids'],scores=[format(v,'.17g') for v in values],
                    order=[base['ids'][i] for i in sorted(range(len(values)),key=lambda i:(-values[i],base['ids'][i]))])))
        path=artifact_path(version,attempt,deployment=self.deployment)
        require(files(path)==base['files'] and (path/'retrieval-proof.json').read_bytes()==base_body,'SERIAL_BUILD_FILES_CHANGED')
        with (path/'retrieval-proof-v3.json').open('xb') as stream:stream.write(canonical(proof))
        body=(path/'retrieval-proof-v3.json').read_bytes()
        self.verified[(version,attempt,hashlib.sha256(body).hexdigest())]=files(path)
        self.verify(version,attempt,body)
        return body

    def verify(self,version,attempt,body):
        require(isinstance(body,bytes) and len(body)<=1024*1024 and identity()==self.pin,'SERIAL_PROOF_SCOPE')
        from aiu04.verifier import strict_json
        proof=strict_json(body.decode(),limit=1024*1024)
        path=artifact_path(version,attempt,deployment=self.deployment)
        require((path/'retrieval-proof-v3.json').read_bytes()==body,'SERIAL_PROOF_FILE_CHANGED')
        base_body=(path/'retrieval-proof.json').read_bytes();base=json.loads(base_body)
        require(set(proof)==set(base)|{'base_retrieval_proof_sha256','reranker'} and
            proof['proof_schema_version']=='catalog-proof-v3' and
            proof['base_retrieval_proof_sha256']==hashlib.sha256(base_body).hexdigest() and
            all(proof[k]==v for k,v in base.items() if k!='proof_schema_version'),'SERIAL_BASE_BINDING')
        r=proof['reranker'];expected=dict(self.pin,ref=f'catalog:{version}/{attempt}/reranker',full_readback='PASS')
        require(set(r)==set(expected)|{'query'} and all(r[k]==v for k,v in expected.items()),'SERIAL_RERANKER_PINS_CHANGED')
        selected=json.loads((path/'profiles.json').read_bytes())[:5];ids=[p['product_id'] for p in selected]
        q=r['query']
        require(set(q)=={'outcome','ids','scores','order'} and q['ids']==ids and
            q['outcome']==('PASS' if ids else 'EMPTY') and isinstance(q['scores'],list) and len(q['scores'])==len(ids),
            'SERIAL_PROOF_QUERY')
        try:
            require(all(isinstance(v,str) and 0<len(v)<=64 and Decimal(v).is_finite() for v in q['scores']), 'SERIAL_PROOF_SCORES')
            values=[Decimal(v) for v in q['scores']]
        except InvalidOperation:raise ValueError('SERIAL_PROOF_SCORES') from None
        require(q['order']==[ids[i] for i in sorted(range(len(ids)),key=lambda i:(-values[i],ids[i]))],'SERIAL_PROOF_ORDER')
        key=(version,attempt,hashlib.sha256(body).hexdigest())
        with self.lock:
            before=files(path)
            if key not in self.verified:
                self._cpu_verify(version,body,'READY')
                require(files(path)==before,'SERIAL_PARENT_CHANGED')
                self.verified[key]=before
            require(self.verified[key]==before,'SERIAL_VERIFIED_FILES_CHANGED')
        return proof

    def verify_retained_parent(self,version,attempt,body):
        require((version,attempt,hashlib.sha256(body).hexdigest()) in RETAINED_PROOFS,'SERIAL_RETAINED_PARENT_SCOPE')
        path=artifact_path(version,attempt,deployment=self.deployment);before=files(path)
        key=(version,attempt,hashlib.sha256(body).hexdigest())
        if key not in self.verified:
            self._cpu_verify(version,body,'READY');self.verified[key]=before
        require(files(path)==self.verified[key],'SERIAL_PARENT_CHANGED')


class SerialProduct:
    engine_version='aiu06-bge-serial-v1'
    ranking_mode='hybrid_bge'
    bge_enabled=True

    def __init__(self,query,artifacts,attempt,body,*,parity_observer=None):
        self.query,self.artifacts,self.attempt,self.body=query,artifacts,attempt,body
        self.parity_observer=parity_observer
        proof=artifacts.verify(query.version,attempt,body)
        self.identity=dict(artifact_ref=proof['reranker']['ref'],proof_sha256=hashlib.sha256(body).hexdigest(),
            retrieval_config=proof['retrieval']['config'],retrieval_code=proof['retrieval']['code_sha256'],
            model_files=proof['retrieval']['model_files_sha256'],base_retrieval_proof_sha256=proof['base_retrieval_proof_sha256'],
            reranker={key: proof['reranker'][key] for key in artifacts.pin})
        self.local=threading.local()

    @contextmanager
    def turn_resources(self,sid,tid,deadline):
        require(not hasattr(self.local,'turn'),'SERIAL_NESTED_TURN')
        root=self.artifacts._root();turn=None
        try:
            with serial_turn(ENTRY,root,deadline,
                    dict(password=self.artifacts.password,generation=self.query.version,proof_sha256=self.identity['proof_sha256']),
                    slot=SLOT,authorize_bge=self.artifacts.window,
                    authorize_minilm=self.artifacts.window if self.artifacts.deployment is not None else None) as turn:
                self.local.turn=turn;self.local.categories={}
                try:
                    require(self.ready(),'SERIAL_PRODUCT_NOT_READY')
                    yield turn
                finally:
                    del self.local.turn;del self.local.categories
        finally:
            if turn is not None:
                root.mkdir(parents=True,exist_ok=True)
                # Only lifecycle metadata, never prompts, credentials or facts.
                (root/'lifecycle.json').write_bytes(canonical(dict(state=turn.state,events=turn.events)))

    def ready(self):
        try:
            self.artifacts.verify(self.query.version,self.attempt,self.body)
            from .bge import available_ram
            return self.artifacts.window.available() and available_ram()>=3*1024**3 and not Path(str(SLOT)+'.blocked').exists()
        except (ValueError,RuntimeError,OSError):return False

    def resolve_categories(self,text):
        require(hasattr(self.local,'turn'),'SERIAL_TURN_REQUIRED')
        if text not in self.local.categories:
            self.local.categories[text]=self.local.turn.retrieval('resolve',dict(text=text))
        return list(self.local.categories[text])

    def __call__(self,candidates,modes,text,*,deadline,top_k=12):
        require(hasattr(self.local,'turn') and top_k==12,'SERIAL_TURN_REQUIRED')
        self.artifacts.verify(self.query.version,self.attempt,self.body)
        ids=self.local.turn.retrieval('rrf',dict(ids=[p['product_id'] for p in candidates],modes=modes,text=text))
        require(isinstance(ids,list) and 0<len(ids)<=16 and len(set(ids))==len(ids) and
            set(ids)<={p['product_id'] for p in candidates},'SERIAL_RRF_IDS_INVALID')
        if self.parity_observer is not None:self.parity_observer('rrf',ids=list(ids))
        rows={p['product_id']:p for p in self.query.details(ids,modes)}
        require(set(rows)==set(ids),'SERIAL_ELIGIBILITY_CHANGED')
        from aiu03.vendor.product_profiles import compact_profile
        ordered=self.local.turn.score(text,ids,[compact_profile(rows[i]) for i in ids],top_k=top_k)
        if self.parity_observer is not None:self.parity_observer('ranked',ids=list(ordered))
        self.artifacts.verify(self.query.version,self.attempt,self.body)
        current={p['product_id']:p for p in self.query.details(ids,modes)}
        require(current==rows and time.monotonic()<deadline,'SERIAL_FACTS_OR_DEADLINE_CHANGED')
        return [dict(current[i],_ranking_mode='hybrid_bge') for i in ordered]
