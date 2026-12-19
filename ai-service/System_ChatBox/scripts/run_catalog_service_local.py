"""Loopback target service. Paid chat requires explicit bounded development mode."""
import argparse
from datetime import datetime, timezone
import json
import sys
import os
from pathlib import Path

from build_baseline_guarded import PROJECT,ROOT
sys.path.insert(0,str(PROJECT))
from src.catalog_control import CatalogControl
from src.catalog_runtime import CatalogArtifacts
from src.catalog_store import CatalogStore
from src.catalog_sync import CatalogService,create_catalog_app
from src.catalog_validation import require
from src.local_mysql import connect_local


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--database',choices=('thesis_ai','thesis_ai_test'),required=True)
    parser.add_argument('--action',choices=('setup','serve','retry-failed'),required=True)
    parser.add_argument('--version')
    parser.add_argument('--job-id')
    parser.add_argument('--manifest-sha256')
    parser.add_argument('--development-chat',action='store_true')
    parser.add_argument('--m7-chat',action='store_true')
    parser.add_argument('--standing-chat',action='store_true')
    parser.add_argument('--log-directory')
    options=parser.parse_args()
    require(not options.development_chat or options.action=='serve','CHAT_DEVELOPMENT_SERVE_ONLY')
    require(not options.m7_chat or options.development_chat and options.database=='thesis_ai','CHAT_M7_MODE_INVALID')
    require(not options.standing_chat or options.development_chat and not options.m7_chat and options.database=='thesis_ai','CHAT_STANDING_MODE_INVALID')
    if options.log_directory:
        # Trusted local launcher only, never a request/browser path. Keep logs outside model artifacts.
        directory=Path(options.log_directory).resolve()
        allowed=(ROOT/'tmp/catalog-service/runs').resolve()
        require(options.action=='serve' and directory.parent==allowed and directory.is_dir(),
                'CATALOG_LOCAL_LOG_TARGET_INVALID')
        for descriptor,name in ((1,'stdout.txt'),(2,'stderr.txt')):
            stream=os.open(directory/name,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
            try:os.dup2(stream,descriptor)
            finally:os.close(stream)
    secret=json.loads(sys.stdin.readline())
    writer_name=options.database+'_writer';reader_name=options.database+'_reader'
    expected={writer_name,reader_name} | ({'service_token'} if options.action=='serve' else set())
    if options.development_chat:expected.add('qwen_key')
    require(set(secret)==expected,'CATALOG_LOCAL_INPUT_SET_INVALID')
    writer=CatalogStore(lambda:connect_local(writer_name,secret[writer_name]))
    reader=CatalogStore(lambda:connect_local(reader_name,secret[reader_name]))
    control=CatalogControl(writer)
    if options.action=='retry-failed':
        control.verify_schema()
        # Model files must be fixed/verified before another expensive build.
        from build_baseline_guarded import model_preflight
        model_preflight()
        state=control.retry_failed(options.version,options.job_id,options.manifest_sha256)
        print(json.dumps(dict(outcome='PASS',database=options.database,version=options.version,state=state)),flush=True)
        return
    if options.action=='setup':
        from baseline_reuse import baseline_hash
        out=ROOT/'docs/verification/evidence/2026-10-10-A05'/f'{options.database}-setup01.json'
        require(not out.exists(),'EXISTING_RECEIPT_NO_OVERWRITE')
        before=baseline_hash(reader.connect)
        require(before[0]==15714,'CATALOG_BASELINE_COUNT_CHANGED_INSPECT_FIRST')
        created=control.initialize_schema();CatalogControl(reader).verify_schema()
        after=baseline_hash(reader.connect)
        require(before==after,'CATALOG_BASELINE_SQL_CHANGED')
        receipt=dict(recorded_utc=datetime.now(timezone.utc).isoformat(),outcome='PASS',database=options.database,
                     control_migration_created=created,active_version=control.pointer()['active_version'],
                     baseline_count=before[0],baseline_full39_hash=before[1],baseline_unchanged=True,
                     limits='Explicit additive schema setup only. No catalog import, artifact build, pointer activation, server, Qwen or web mutation.')
        out.write_text(json.dumps(receipt,indent=2),encoding='utf-8')
        print(json.dumps(receipt),flush=True)
        return
    control.verify_schema()
    from offline_model import load_model
    model,files=load_model()
    runtime=CatalogArtifacts(PROJECT/'runtime-artifacts/generations',reader,model)
    service=CatalogService(writer,runtime.build,runtime.verify)
    from src.target_chat import create_target_app
    client=None
    if options.development_chat:
        from src.development_qwen import DevelopmentQwen
        from src.standing_budget import StandingBudget
        ledger=PROJECT/'runtime-artifacts/development/qwen-budget.sqlite'
        client=DevelopmentQwen(secret.pop('qwen_key'),PROJECT/'runtime-artifacts/development/qwen-budget.sqlite',
                               grant_id='M7-2026-10-17' if options.m7_chat else None,
                               audit_enabled=options.m7_chat,
                               budget=StandingBudget(ledger) if options.standing_chat else None)
        require(not client.budget.summary().get('expired',False),'CHAT_M7_SESSION_EXPIRED')
        if options.standing_chat:
            # Accounting-reader rollout only; old engine/model/token policy stay.
            import hashlib
            reader_summary=client.budget.summary()
            require({'branch_reserved_usd','historical_outside_policy_usd'}<=set(reader_summary),'COMPATIBLE_READER_NOT_LOADED')
            reader_file=PROJECT/'src/standing_budget.py'
            print(json.dumps(dict(reader_capability='AIU06_L1_RESERVED_AWARE',
                reader_source_sha256=hashlib.sha256(reader_file.read_bytes()).hexdigest(),
                policy=reader_summary['policy'],inference=False)),flush=True)
        if options.standing_chat:
            # A provider/key outage must not stop catalog preparation, or FX
            # recovery would depend on the paid chat service being available.
            from src.development_budget import BudgetBlocked
            try:client.preflight()
            except BudgetBlocked:print(json.dumps(dict(provider_preflight='NOT_READY',catalog_service='CONTINUES',inference=False)),flush=True)
        else:client.preflight() # GET only; never renew historical grants.
    app,target=create_target_app(service,runtime,reader,secret['service_token'],client=client)
    import uvicorn
    # No autoreload/multiple workers/public interfaces/access payload logs.
    # A port collision fails; it does not stop another owner's process.
    try:uvicorn.run(app,host='127.0.0.1',port=8000,workers=1,access_log=False,log_level='warning')
    finally:
        if client is not None:client.http.close()


if __name__=='__main__':
    try:main()
    except Exception as exc:
        print(json.dumps(dict(outcome='FAIL',error_type=type(exc).__name__)),flush=True)
        sys.exit(1)
