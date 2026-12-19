"""Run only explicit local AI-test schema fixtures, credentials supplied on stdin."""
from datetime import datetime, timezone
import argparse
import hashlib
import io
import json
from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'System_ChatBox'))
from src.local_mysql import connect_local
from src.catalog_store import CatalogStore
import tests.test_catalog_store_mysql as tests

parser=argparse.ArgumentParser()
parser.add_argument('--suite',choices=('store','query'),default='store')
parser.add_argument('--attempt',type=int,choices=(1,2),default=1)
options=parser.parse_args()


def baseline_hash(connect):
    digest = hashlib.sha256()
    connection = connect()
    try:
        with connection.cursor() as cursor:
            cursor.execute('SELECT * FROM products ORDER BY product_id')
            rows = cursor.fetchall()
        for row in rows:
            digest.update(json.dumps(row, ensure_ascii=False, separators=(',', ':'), default=str).encode('utf-8'))
            digest.update(b'\n')
        return len(rows), digest.hexdigest()
    finally: connection.close()


def main():
    output = ROOT / f'docs/verification/evidence/2026-10-10-A04/{options.suite}-mysql{options.attempt:02}.json'
    log = output.with_suffix('.log')
    if output.exists() or log.exists(): raise ValueError('EXISTING_RECEIPT_NO_OVERWRITE')
    secret = json.loads(sys.stdin.readline())
    connect = lambda: connect_local('thesis_ai_test_writer', secret['thesis_ai_test_writer'])
    before = baseline_hash(connect)
    suite_module = tests
    suite_class = tests.CatalogStoreMysqlTests
    if options.suite == 'query':
        import tests.test_catalog_query_mysql as query_tests
        suite_module,suite_class = query_tests,query_tests.CatalogQueryMysqlTests
    suite_module.CONNECT = connect
    # skipIf is evaluated at module import, so explicitly enable only this class.
    suite_class.__unittest_skip__ = False
    stream = io.StringIO()
    result = unittest.TextTestRunner(stream=stream, verbosity=2).run(unittest.defaultTestLoader.loadTestsFromTestCase(suite_class))
    after = baseline_hash(connect)
    reader = lambda: connect_local('thesis_ai_test_reader', secret['thesis_ai_test_reader'])
    read_only = CatalogStore(reader)
    with read_only.transaction() as cursor:
        cursor.execute('SELECT version FROM ai_catalog_generations ORDER BY created_at LIMIT 1')
        version = cursor.fetchone()['version']
    readback = read_only.status(version)
    denied = False
    connection = reader()
    try:
        with connection.cursor() as cursor:
            try: cursor.execute("UPDATE ai_catalog_generations SET state='FAILED' WHERE version=%s", (version,))
            except Exception as exc: denied = getattr(exc, 'args', [None])[0] == 1142
        connection.rollback()
    finally: connection.close()
    receipt = dict(recorded_utc=datetime.now(timezone.utc).isoformat(), layer='REAL MySQL8.0.46/TLS isolated thesis_ai_test; synthetic catalog fixtures',
                   tests=result.testsRun, failures=len(result.failures), errors=len(result.errors),
                   baseline_products_count=before[0], baseline_products_full39_hash_before=before[1],
                   baseline_products_full39_hash_after=after[1], baseline_unchanged=before == after,
                   reader_lookup=bool(readback), reader_update_denied_1142=denied,
                   outcome='PASS' if result.wasSuccessful() and before == after and denied else 'FAIL',
                   limits='No dev schema writes, index build, prepare/READY, active pointer, HTTP, Qwen or web publication; test rows retained.')
    log.write_text(stream.getvalue(), encoding='utf-8')
    output.write_text(json.dumps(receipt, indent=2), encoding='utf-8')
    print(json.dumps(receipt))
    return 0 if receipt['outcome'] == 'PASS' else 1


if __name__ == '__main__':
    try: sys.exit(main())
    except Exception as exc:
        # No native DB error strings or credentials on stdout.
        print(json.dumps(dict(outcome='HARNESS_FAILED', error_type=type(exc).__name__)))
        sys.exit(1)
