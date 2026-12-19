"""Concrete paid evidence for a cold serial controller; paid HTTP requires no model child."""
from copy import deepcopy
import os
from pathlib import Path
from .authorization import (AI,PRODUCT,LiveGrant,amount,iso_process_time,process_time,python_processes,
    read,require,runtime_sources,sha,isolated_callers)


class SerialRuntimeEvidence:
    def __init__(self,manifest,control,product):
        from .serial_product import SerialProduct
        require(type(product) is SerialProduct,'LIVE_SERIAL_PRODUCT_REQUIRED')
        self.manifest=deepcopy(manifest);self.control=control;self.product=product;self.budget=None

    def verify(self,*,need_web):
        m=self.manifest
        require({p.relative_to(PRODUCT).as_posix():sha(p) for p in runtime_sources()}==m['source_pins'],'LIVE_SOURCE_SET_CHANGED')
        for row in m['files'].values():
            path=Path(row['path']).resolve()
            require(path.is_relative_to(PRODUCT.resolve()) and sha(path)==row['sha256'],'LIVE_SOURCE_PIN_CHANGED')
        isolated=isolated_callers(m)
        if not isolated:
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
            if role=='ai':
                require(record['pid']==os.getpid() and record['role']=='engine' and record['paid'] is True and
                    record['manifest_sha256']==sha(Path(m['context_path']).parent/'manifest.json'),'LIVE_SERIAL_RUNTIME_NOT_SELF')
                allowed.add(record['pid'])
            else:
                require(role=='web' and Path(record['artifact']).resolve()==Path(m['files']['web_jar']['path']).resolve() and
                    record['sha256'].lower()==m['files']['web_jar']['sha256'].lower() and record['mode']=='GUARDED_SHARED_LEDGER' and
                    record['composition']=='BGE_SERIAL_LIVE','LIVE_WEB_ARTIFACT_CHANGED')
        # No wildcard child allowance. Extraction runs before MiniLM starts;
        # verifier runs only after BGE has been reaped. An orphan blocks spend.
        require(set(python_processes())==allowed,'LIVE_UNREVIEWED_PYTHON_CALLER')
        pointer=self.control.pointer();catalog=m['catalog']
        require((pointer['active_version'],pointer['manifest_sha256'],pointer['revision'])==
            (catalog['version'],catalog['manifest_sha256'],catalog['ai_revision']),'LIVE_CATALOG_CHANGED')
        proof=Path(catalog['proof_path']).resolve()
        require(proof.is_relative_to((AI/'tmp/aiu-staging/aiu03/artifacts').resolve()) and sha(proof)==catalog['proof_sha256'],'LIVE_PROOF_CHANGED')
        require(self.product.identity['reranker']==m['bge_identity'] and self.product.ready(),'LIVE_SERIAL_PRODUCT_NOT_READY')
        from .serial_product_window import read_permit
        permit,_,_=read_permit(m['serial_model_permit'])
        require(permit==self.product.artifacts.window.path,'LIVE_SERIAL_MODEL_PERMIT_CHANGED')
        if not need_web:
            require(self.budget is not None,'LIVE_BUDGET_EVIDENCE_REQUIRED')
            summary=self.budget.summary()
            require(amount(summary['unresolved_reserved_usd'])==0 and not summary['unsafe_cost'] and not summary['paused'] and
                amount(summary['branch_reserved_usd'])==0 and amount(summary['historical_outside_policy_usd'])==0,'LIVE_LEDGER_DRAIN_REQUIRED')
            require(amount(summary['available_usd'])>=LiveGrant.MAX_USD and summary['claims']+LiveGrant.MAX_CALLS<=summary['max_requests'],'LIVE_STANDING_CAP_NOT_READY')
