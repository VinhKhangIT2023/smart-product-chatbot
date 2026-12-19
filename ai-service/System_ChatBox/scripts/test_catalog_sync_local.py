"""Explicit isolated lifecycle/HTTP test with real offline model and indexes.

Test SQL fixtures remain. No web writes, paid inference, secret output, public
listener, baseline replacement or destructive cleanup is performed.
"""
from datetime import datetime, timezone
import argparse
import hashlib
import io
import json
import os
import shutil
import socket
import sys
import time
import unittest

from build_baseline_guarded import ROOT, PROJECT, MODEL_PATH, model_preflight, forbid_network
sys.path.insert(0, str(PROJECT))
from src.catalog_control import CatalogControl
from src.catalog_store import CatalogStore
from src.catalog_validation import require
from src.catalog_runtime import CatalogArtifacts
from src.catalog_sync import CatalogService, create_catalog_app
from src.local_mysql import connect_local
from baseline_reuse import baseline_preflight, baseline_hash
from offline_model import load_model

VERSION = '03122b48-d778-4b52-bb51-e8b724cd0dc7'
EVIDENCE = ROOT / 'docs/verification/evidence/2026-10-10-A05'


def run_tests(module, klass, connect=None):
    if connect is not None:
        module.CONNECT=connect;klass.__unittest_skip__=False
    stream=io.StringIO()
    result=unittest.TextTestRunner(stream=stream,verbosity=2).run(unittest.defaultTestLoader.loadTestsFromTestCase(klass))
    return result,stream.getvalue()


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--mode',choices=('lifecycle','control','restart','network'),default='lifecycle')
    parser.add_argument('--attempt',type=int,choices=(1,2,3),default=1)
    options=parser.parse_args()
    out=EVIDENCE/f'{options.mode}{options.attempt:02}.json';log=out.with_suffix('.log')
    require(not out.exists() and not log.exists(),'EXISTING_RECEIPT_NO_OVERWRITE')
    started=time.monotonic();secret=json.loads(sys.stdin.readline())
    expected={'thesis_ai_test_writer','thesis_ai_test_reader'} | ({'service_token'} if options.mode=='network' else set())
    require(set(secret)==expected,'CATALOG_TEST_ACCOUNTS_ONLY')
    writer=CatalogStore(lambda:connect_local('thesis_ai_test_writer',secret['thesis_ai_test_writer']))
    reader=CatalogStore(lambda:connect_local('thesis_ai_test_reader',secret['thesis_ai_test_reader']))
    baseline=baseline_hash(reader.connect)
    lines=[]
    receipt=dict(recorded_utc=datetime.now(timezone.utc).isoformat(),mode=options.mode,layer='Isolated AI-test SQL/TLS; real MiniLM/Chroma; in-process HTTP and control fixtures')
    try:
        if options.mode in ('lifecycle','control'):
            import tests.test_catalog_sync_http as http_tests
            results=[]
            for klass in (http_tests.CatalogHttpTests,http_tests.CatalogServiceTests):
                result,text=run_tests(http_tests,klass);results.append(result);lines.append(text)
            require(all(r.wasSuccessful() for r in results),'CATALOG_HTTP_UNIT_FAILED')
            receipt['http_unit_tests']=sum(r.testsRun for r in results)
            control=CatalogControl(writer)
            receipt['migration_created']=control.initialize_schema()
            if options.mode=='lifecycle':
                require(control.pointer()['active_version'] is None,'CATALOG_TEST_ALREADY_ACTIVE_INSPECT_FIRST')
            else:
                require(control.pointer()['active_version']==VERSION,'CATALOG_TEST_POINTER_CHANGED_INSPECT_FIRST')
        else:
            CatalogControl(reader).verify_schema()

        print(json.dumps(dict(phase='OFFLINE_MODEL_LOAD',mode=options.mode)),flush=True)
        model,files=load_model()
        runtime=CatalogArtifacts(PROJECT/'runtime-artifacts/generations',reader,model,
                                 reuse=lambda products:baseline_preflight(products)[0])
        service=CatalogService(writer,runtime.build,runtime.verify)
        if options.mode=='lifecycle':
            manifest,products=reader.snapshot(VERSION)
            receipt['prepare_accepted']=service.control.prepare(VERSION,manifest.job_id,manifest.sha256)
            print(json.dumps(dict(phase='DURABLE_PREPARE_BUILD',version=VERSION)),flush=True)
            require(service.run_once(),'CATALOG_PREPARE_NOT_CLAIMED')
            row,attempt=service.control.proof_record(VERSION)
            require(row['state']=='READY','CATALOG_PREPARE_DID_NOT_FINISH')
            receipt['attempt']=attempt
            receipt['proof_sha256']=hashlib.sha256(row['proof_body']).hexdigest()
            receipt['initial_activate']=service.control.activate(VERSION,manifest.job_id,manifest.sha256,None,service.ensure_verified)
        if options.mode in ('lifecycle','control'):
            manifest,products=reader.snapshot(VERSION)
            # Actual routes/state/proof, still an ASGI test transport rather
            # than a running network listener or web W09 integration.
            from fastapi.testclient import TestClient
            token='t'*43 # Explicit synthetic harness credential, not deployed.
            client=TestClient(create_catalog_app(service,token,worker_enabled=False))
            headers={'Authorization':'Bearer '+token,'Content-Type':'application/json'}
            base='/internal/catalog/generations/'+VERSION
            source=PROJECT/'runtime-artifacts/generation-inputs'/VERSION
            request=dict(job_id=manifest.job_id,manifest_sha256=manifest.sha256)
            checks={}
            checks['manifest_retry']=client.put(base+'/manifest',content=(source/'manifest.json').read_bytes(),headers=headers).status_code==200
            checks['chunk_retry']=client.put(base+'/chunks/0',content=(source/'chunk-00000.json').read_bytes(),headers=headers).json()['added'] is False
            checks['prepare_retry']=client.post(base+'/prepare',json=request,headers=headers).status_code==200
            status=client.get(base,headers=headers)
            checks['status_full_proof']=status.status_code==200 and status.json()['proof']['product_count']==15714 and status.json()['state']=='ACTIVE'
            active=client.get('/internal/catalog/active',headers=headers)
            checks['active_exact']=active.status_code==200 and active.json()['active_version']==VERSION and active.json()['manifest_sha256']==manifest.sha256
            ack=client.post(base+'/activate',json={**request,'expected_active_version':None},headers=headers)
            checks['ack_lost_idempotent']=ack.status_code==200 and ack.json()['revision']==active.json()['revision']
            checks['changed_manifest_conflict']=client.put(base+'/manifest',content=(source/'manifest.json').read_bytes()+b' ',headers=headers).status_code==409
            checks['no_auth']=client.get('/internal/catalog/active').status_code==401
            require(all(checks.values()),'CATALOG_REAL_HTTP_FAILED');receipt['real_asgi_checks']=checks

            import tests.test_catalog_control_mysql as control_tests
            result,text=run_tests(control_tests,control_tests.CatalogControlMysqlTests,writer.connect)
            lines.append(text);receipt['control_mysql_tests']=result.testsRun
            require(result.wasSuccessful(),'CATALOG_CONTROL_MYSQL_FAILED')
            # Restore the originally verified historical generation through
            # CAS, including full real artifact verification. No SQL reset.
            expected=service.control.pointer()['active_version']
            receipt['after_control_fixture_rollback']=service.control.activate(VERSION,manifest.job_id,manifest.sha256,expected,service.ensure_verified)
            require(receipt['after_control_fixture_rollback']['active_version']==VERSION,'CATALOG_TEST_ROLLBACK_FAILED')
            denied=False;connection=reader.connect()
            try:
                with connection.cursor() as cursor:
                    try:cursor.execute('UPDATE ai_generation_control SET revision=revision WHERE id=1')
                    except Exception as exc:denied=getattr(exc,'args',[None])[0]==1142
                connection.rollback()
            finally:connection.close()
            require(denied,'CATALOG_READER_WRITE_ALLOWED');receipt['reader_update_denied_1142']=denied
        elif options.mode=='network':
            from catalog_network_checks import network_checks
            receipt['network']=network_checks(service,secret['service_token'],VERSION)
            receipt['owned_server_stopped']=True
        else:
            service.control.verify_schema()
            active=json.loads(service.active_bytes()) # Cache empty: full proof/index/SQL readback.
            require(active['active_version']==VERSION,'CATALOG_RESTART_POINTER_MISMATCH')
            row,attempt=service.control.proof_record(VERSION)
            receipt.update(active_version=VERSION,revision=active['revision'],attempt=attempt,
                           proof_sha256=hashlib.sha256(row['proof_body']).hexdigest(),
                           product_index_sha256=active['proof']['product_index']['sha256'],
                           category_index_sha256=active['proof']['category_index']['sha256'],
                           full_fresh_process_readback='PASS')
        after=baseline_hash(reader.connect)
        require(baseline==after,'CATALOG_BASELINE_SQL_CHANGED')
        receipt.update(outcome='PASS',baseline_full39_hash=baseline[1],baseline_count=baseline[0],baseline_unchanged=True,
                       model_files=files,duration_seconds=time.monotonic()-started,
                       limits='AI-test only. Control fixtures use fake verifier solely for CAS/fencing; frozen model/index verification is real. Network mode uses an owned ephemeral loopback listener, otherwise ASGI transport only. No dev DB/pointer, web W09 publication/A06 chat/Qwen or relevance/final science.')
    except Exception as exc:
        receipt.update(outcome='FAIL',error_type=type(exc).__name__,safe_code=str(exc) if isinstance(exc,ValueError) and str(exc).startswith('CATALOG_') else None,
                       limits='Retained SQL/artifacts; inspect before retry. No blind reset/drop or proof bypass.')
    log.write_text('\n'.join(lines),encoding='utf-8')
    out.write_text(json.dumps(receipt,indent=2),encoding='utf-8')
    print(json.dumps({k:v for k,v in receipt.items() if k!='model_files'}),flush=True)
    return 0 if receipt['outcome']=='PASS' else 1


if __name__=='__main__':sys.exit(main())
