"""A04 SQL/query regression against the additive A05 schema, no model/LLM."""
from datetime import datetime, timezone
import json
import sys

from build_baseline_guarded import ROOT,PROJECT
sys.path.insert(0,str(PROJECT))
from src.local_mysql import connect_local
from src.catalog_control import CatalogControl
from src.catalog_store import CatalogStore
from src.catalog_validation import require
from baseline_reuse import baseline_hash
from test_catalog_sync_local import run_tests


def main():
    out=ROOT/'docs/verification/evidence/2026-10-10-A05/previous-mysql01.json'
    log=out.with_suffix('.log')
    require(not out.exists() and not log.exists(),'EXISTING_RECEIPT_NO_OVERWRITE')
    secret=json.loads(sys.stdin.readline())
    require(set(secret)=={'thesis_ai_test_writer','thesis_ai_test_reader'},'CATALOG_TEST_ACCOUNTS_ONLY')
    connect=lambda:connect_local('thesis_ai_test_writer',secret['thesis_ai_test_writer'])
    reader=lambda:connect_local('thesis_ai_test_reader',secret['thesis_ai_test_reader'])
    before=baseline_hash(reader);pointer=CatalogControl(CatalogStore(reader)).pointer()
    import tests.test_catalog_store_mysql as store_tests
    import tests.test_catalog_query_mysql as query_tests
    results=[];lines=[]
    for module,klass in ((store_tests,store_tests.CatalogStoreMysqlTests),(query_tests,query_tests.CatalogQueryMysqlTests)):
        result,text=run_tests(module,klass,connect);results.append(result);lines.append(text)
    after=baseline_hash(reader);current=CatalogControl(CatalogStore(reader)).pointer()
    receipt=dict(recorded_utc=datetime.now(timezone.utc).isoformat(),tests=sum(r.testsRun for r in results),
                 failures=sum(len(r.failures) for r in results),errors=sum(len(r.errors) for r in results),
                 baseline_unchanged=before==after,pointer_unchanged=pointer==current,baseline_full39_hash=before[1],
                 outcome='PASS' if all(r.wasSuccessful() for r in results) and before==after and pointer==current else 'FAIL',
                 layer='Real AI-test MySQL/TLS; A04 storage/query fixtures after A05 migration; no model/HTTP/Qwen/dev/web writes')
    log.write_text('\n'.join(lines),encoding='utf-8');out.write_text(json.dumps(receipt,indent=2),encoding='utf-8')
    print(json.dumps(receipt),flush=True)
    return 0 if receipt['outcome']=='PASS' else 1


if __name__=='__main__':
    try:sys.exit(main())
    except Exception as exc:
        print(json.dumps(dict(outcome='HARNESS_FAILED',error_type=type(exc).__name__)))
        sys.exit(1)
