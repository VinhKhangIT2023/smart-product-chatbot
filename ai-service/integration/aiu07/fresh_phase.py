"""One bounded CPU build; the pinned parent remains immutable historical evidence."""
import hashlib
import json
from pathlib import Path
from uuid import uuid4

from aiu06.serial_runtime import require, SerialError
from src.catalog_validation import raw_json, CatalogInvalid


def require_parent_proof(verified, body):
    # The verifier preserves JSON decimals. Parsing the same bytes as floats
    # rejects unchanged values such as 2e-7; keep the exact parser on both sides.
    require(verified == raw_json(body), 'MAINTENANCE_PARENT_PROOF_CHANGED')


def require_v3_parent_base(body, base_body):
    # The approved parent SHA binds its historical reranker identity. Only its
    # compact base is CPU-verified here; no parent scores/vectors certify the
    # successor's BGE attestation. Vector reuse requires its own explicit mode.
    proof, base = raw_json(body), raw_json(base_body)
    require(proof['proof_schema_version'] == 'catalog-proof-v3'
            and base['proof_schema_version'] == 'catalog-proof-v2'
            and set(proof) == set(base) | {'base_retrieval_proof_sha256', 'reranker'}
            and proof['base_retrieval_proof_sha256'] == hashlib.sha256(base_body).hexdigest()
            and all(proof[k] == v for k, v in base.items() if k != 'proof_schema_version'),
            'MAINTENANCE_PARENT_BASE_CHANGED')


def require_build_vectors(operation,proof,count):
    retrieval=proof['retrieval']
    require(type(count) is int and count>0 and all(type(retrieval[k]) is int for k in ('encoded_vectors','reused_vectors')),
            'MAINTENANCE_VECTOR_COUNTS_INVALID')
    if operation=='build-reuse':
        require(retrieval['encoded_vectors']==0 and retrieval['reused_vectors']==count,
                'MAINTENANCE_REUSE_ONLY_REQUIRED')
    else:
        require(operation=='build-fresh' and retrieval['reused_vectors']==0 and
                retrieval['encoded_vectors']==count,'MAINTENANCE_FRESH_BUILD_REQUIRED')


class FreshPhase:
    def __init__(self,startup,run,deployment):
        from aiu06.serial_identity import AI
        from aiu06.retrieval import snapshot_artifact
        from aiu06.serial_product import files
        from src.catalog_store import CatalogStore
        from src.catalog_control import CatalogControl
        from src.catalog_artifacts import artifact_path,verify_artifact
        from aiu03.retrieval import CompactArtifacts
        fields={'password','generation','proof_sha256','maintenance_operation','nonce','deadline'}
        operation=startup['maintenance_operation']
        require(set(startup)==(fields|{'attempt'} if operation != 'verify-parent' else fields)
                and operation in ('verify-parent','build-fresh','build-reuse','build-repriced'), 'MAINTENANCE_STARTUP_SCOPE')
        if operation == 'build-repriced':
            from aiu07.controller_snapshot import ControllerCatalogStore
            store=ControllerCatalogStore(lambda:deployment.connect('reader',startup['password']))
        else:
            store=CatalogStore(lambda:deployment.connect('reader',startup['password']))
        control=CatalogControl(store);pointer=control.pointer();parent=pointer['active_version']
        record,old_attempt=control.proof_record(parent)
        if operation in ('verify-parent','build-repriced'):
            expected_parent = startup['generation'] if operation == 'verify-parent' else parent
            require(parent==expected_parent and hashlib.sha256(record['proof_body']).hexdigest()==
                    startup['proof_sha256'], 'MAINTENANCE_PARENT_CHANGED')
        original=artifact_path(deployment.artifact_root,parent,old_attempt)
        before=files(original)
        workspace=deployment.snapshot_root/uuid4().hex[:8]
        snapshot_artifact(deployment.artifact_root,parent,old_attempt,workspace)
        inputs=json.loads((AI/'docs/verification/evidence/2026-10-28-aiu-03/inputs01.json').read_bytes())
        model_path=__import__('pathlib').Path(inputs['model_path'])
        require(all(hashlib.sha256((model_path/r['name']).read_bytes()).hexdigest()==r['sha256']
                    for r in inputs['model_files']), 'SERIAL_MINILM_FILES_CHANGED')
        import torch
        torch.set_num_threads(2)
        from sentence_transformers import SentenceTransformer
        model=SentenceTransformer(str(model_path),device='cpu',local_files_only=True,
                                  trust_remote_code=False,token=False,model_kwargs={'use_safetensors':True})
        require(model.max_seq_length==128 and model.get_embedding_dimension()==384,'SERIAL_MINILM_CONFIG_CHANGED')

        class FreshArtifacts(CompactArtifacts):
            def verify(inner,version,attempt,body):
                if version==parent and attempt==old_attempt:
                    require(body==record['proof_body'], 'MAINTENANCE_PARENT_CHANGED')
                    try:
                        schema=raw_json(body)['proof_schema_version']
                        if schema=='catalog-proof-v1':
                            manifest,products=store.snapshot(version)
                            verified,_=verify_artifact(inner.root,version,attempt,manifest,products,model)
                            require_parent_proof(verified,body)
                        else:
                            require(schema=='catalog-proof-v3','MAINTENANCE_PARENT_SCHEMA')
                            base_body=artifact_path(inner.root,version,attempt).joinpath('retrieval-proof.json').read_bytes()
                            require_v3_parent_base(body,base_body)
                            verified = super().verify(version,attempt,base_body)
                            if operation == 'build-repriced':
                                return verified
                    except Exception as error:
                        # CatalogService wraps this failure. Retain a safe child
                        # code without SQL, credentials or raw exception bodies.
                        code=str(error) if isinstance(error,(CatalogInvalid,SerialError)) else 'PARENT_VERIFY_FAILED'
                        Path(run,'parent-verification-failure.json').write_text(
                            json.dumps(dict(code=code,type=type(error).__name__)),encoding='utf-8')
                        raise
                    return None
                return super().verify(version,attempt,body)

        if operation=='build-reuse':
            # Existing AIU06 builder checks all inputs and physical parent bytes.
            # reuse_only refuses changed inputs; it never falls back to encoding.
            from aiu06.retrieval import _BuildCacheArtifacts
            base=_BuildCacheArtifacts(workspace,store,model,inputs['model_files'],
                                      workspace_root=deployment.snapshot_root,reuse_only=True)
        else:
            base=FreshArtifacts(workspace,store,model,inputs['model_files'])
        if operation=='verify-parent':
            base.verify(parent,old_attempt,record['proof_body'])
            self.result=dict(parent_verified=True,files=before)
        else:
            version,attempt=startup['generation'],startup['attempt']
            with store.transaction() as cursor:
                cursor.execute('SELECT g.state,p.attempt,p.lease_until>UTC_TIMESTAMP(6) alive '
                               'FROM ai_catalog_generations g JOIN ai_generation_preparations p USING(version) '
                               'WHERE g.version=%s',(version,))
                row=cursor.fetchone()
                require(row and row['state']=='PREPARING' and row['attempt']==attempt and row['alive'],
                        'SERIAL_BUILD_LEASE_CHANGED')
            manifest,products=store.snapshot(version)
            if operation == 'build-repriced':
                from continuous_demo.reprice import build_repriced
                require(manifest.parent_version == parent, 'CONTINUOUS_REPRICE_PARENT_CHANGED')
                previous = base.verify(parent, old_attempt, record['proof_body'])
                require(previous is not None, 'CONTINUOUS_REPRICE_PARENT_REQUIRES_V3')
                previous_profiles, previous_vectors, _ = previous
                del previous, _
                body = build_repriced(base, version, attempt, manifest, products,
                                      artifact_path(workspace, parent, old_attempt), previous_profiles, previous_vectors)
            else:
                body=base.build(version,attempt,manifest,products)
                require_build_vectors(operation,json.loads(body),len(products))
            source=artifact_path(workspace,version,attempt)
            destination=artifact_path(deployment.artifact_root,version,attempt)
            destination.parent.mkdir(parents=True,exist_ok=True)
            import shutil
            shutil.copytree(source,destination)  # Exclusive target; no overwrite/reset.
            require(files(destination)==files(source),'MAINTENANCE_NEW_ARTIFACT_CHANGED')
            profiles=json.loads((destination/'profiles.json').read_bytes())[:5]
            self.result=dict(base_body=body.decode(),ids=[p['product_id'] for p in profiles],
                             documents=[p['text'] for p in profiles],files=files(destination))
        require(control.pointer()==pointer and files(original)==before,'MAINTENANCE_PARENT_CHANGED')

    def call(self,operation,payload):
        require(operation=='build_result' and payload=={},'MAINTENANCE_OPERATION_SCOPE')
        return self.result

    def close(self):
        pass
