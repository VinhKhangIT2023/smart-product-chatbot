"""Fresh-table-only Dataset1 baseline import; never replace/drop/update source.

Credentials arrive through a local PowerShell parent over stdin, not arguments.
DDL is committed by MySQL; a failed insert leaves the new table in place for
inspection. Existing tables always block a rerun, including a partial failure.
"""
import csv
from decimal import Decimal
import hashlib
import json
from pathlib import Path
import re
import sys
from datetime import datetime, timezone

import pymysql

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from src.local_mysql import ACCOUNTS, connect_local

ROOT = Path(__file__).resolve().parents[2]
CSV = ROOT / 'Dataset/Dataset1 Home & Kitchen 40k v4/Data_Cleaning/amazon_home_kitchen_catalog_ready.csv'
CSV_SHA = '8b9ff00178b9daef11691f1930b6dbebd14a7de0b54c6ea735eebd6767cdb1c0'
HEADER = ('product_id title main_category price description image_url currency category_path leaf_category brand color material product_dimensions_raw size_raw style features details_json embedding_text has_valid_price has_image_url image_url_verified source_file source_row color_raw colors_json color_status color_rule color_needs_review size_dim1_cm size_dim2_cm size_source size_confidence size_status size_needs_review size_evidence size_rule size_basis size_label dq_flags').split()
FLAGS = {'has_valid_price', 'has_image_url', 'image_url_verified', 'color_needs_review', 'size_needs_review'}
DECIMALS = {'price', 'size_dim1_cm', 'size_dim2_cm'}
REQUIRED = {'product_id', 'title', 'main_category', 'price', 'currency', 'leaf_category', 'embedding_text', 'details_json', 'colors_json', 'source_row'} | FLAGS
INDEXES = {'price', 'leaf_category', 'main_category', 'brand', 'size_dim1_cm'}


def convert_row(raw):
    if set(raw) != set(HEADER) or any(v is None for v in raw.values()):
        raise ValueError('COLUMN_SET_OR_ROW_WIDTH')
    values = []
    for name in HEADER:
        value = raw[name]
        if len(value.encode('utf-8')) > 256 * 1024:
            raise ValueError('FIELD_LIMIT')
        if value == '':
            if name in REQUIRED:
                raise ValueError('REQUIRED_FIELD_MISSING')
            values.append(None)
        elif name in DECIMALS:
            number = Decimal(value)
            if not number.is_finite() or number <= 0 or number >= Decimal('1000000000000') or number != number.quantize(Decimal('.000001')):
                raise ValueError('DECIMAL_VALUE_OR_SCALE')
            values.append(number)
        elif name in FLAGS or name == 'source_row':
            if not re.fullmatch(r'0|[1-9][0-9]*', value):
                raise ValueError('INTEGER_FORMAT')
            number = int(value)
            if (name in FLAGS and number not in (0, 1)) or number > 2**63 - 1:
                raise ValueError('INTEGER_RANGE')
            values.append(number)
        else:
            values.append(value)
    if not re.fullmatch(r'[A-Z0-9]{10}', raw['product_id']) or raw['currency'] != 'USD':
        raise ValueError('SOURCE_ID_OR_CURRENCY')
    if not isinstance(json.loads(raw['details_json']), dict) or not isinstance(json.loads(raw['colors_json']), list):
        raise ValueError('JSON_SHAPE')
    return tuple(values)


def read_catalog():
    if hashlib.sha256(CSV.read_bytes()).hexdigest() != CSV_SHA:
        raise ValueError('DATASET_SNAPSHOT_CHANGED')
    csv.field_size_limit(1024 * 1024)
    with CSV.open(encoding='utf-8-sig', newline='') as file:
        reader = csv.DictReader(file)
        if reader.fieldnames != HEADER:
            raise ValueError('HEADER_ORDER_CHANGED')
        rows = [convert_row(raw) for raw in reader]
    if len(rows) != 15714 or len({r[0] for r in rows}) != 15714:
        raise ValueError('SOURCE_COUNT_OR_DUPLICATE_ID')
    return rows


def ddl():
    columns = []
    for name in HEADER:
        kind = ('VARCHAR(64) COLLATE utf8mb4_bin' if name == 'product_id' else
                'DECIMAL(18,6)' if name in DECIMALS else
                'TINYINT UNSIGNED' if name in FLAGS else
                'BIGINT UNSIGNED' if name == 'source_row' else 'LONGTEXT')
        columns.append(f'`{name}` {kind}' + (' NOT NULL' if name in REQUIRED else ' NULL'))
    columns.append('PRIMARY KEY (`product_id`)')
    for name in sorted(INDEXES):
        columns.append(f'INDEX `idx_{name}` (`{name}`' + ('' if name in DECIMALS else '(191)') + ')')
    return 'CREATE TABLE `products` (' + ','.join(columns) + ') ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci'


INSERT = 'INSERT INTO `products` (' + ','.join('`' + n + '`' for n in HEADER) + ') VALUES (' + ','.join(['%s'] * len(HEADER)) + ')'


def create_fresh(connection, database):
    with connection.cursor() as cursor:
        cursor.execute('SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=%s', (database,))
        if cursor.fetchone()[0] != 0:
            raise ValueError('TARGET_SCHEMA_NOT_EMPTY_NO_REPLACE')
        cursor.execute(ddl())


def prove_test_rollback(writer, reader, row):
    with writer.cursor() as cursor:
        cursor.execute(INSERT, row)
        try:
            cursor.execute(INSERT, row)
        except pymysql.IntegrityError as error:
            if error.args[0] != 1062:
                raise
        else:
            raise AssertionError('DUPLICATE_NOT_REJECTED')
    writer.rollback()
    with writer.cursor() as cursor:
        cursor.execute('SELECT COUNT(*) FROM products')
        assert cursor.fetchone()[0] == 0
    with reader.cursor() as cursor:
        try:
            cursor.execute(INSERT, row)
        except pymysql.OperationalError as error:
            if error.args[0] != 1142:
                raise
        else:
            reader.rollback()
            raise AssertionError('READER_WRITE_ACCEPTED')
    reader.rollback()


def insert_and_verify(connection, rows, database):
    expected = {r[0]: r for r in rows}
    try:
        with connection.cursor() as cursor:
            cursor.execute('SELECT @@session.max_allowed_packet, @@session.sql_mode')
            packet, mode = cursor.fetchone()
            assert packet >= 4 * 1024 * 1024 and 'STRICT_TRANS_TABLES' in mode
            for start in range(0, len(rows), 100):
                cursor.executemany(INSERT, rows[start:start + 100])
            cursor.execute('SELECT ' + ','.join('`' + n + '`' for n in HEADER) + ' FROM products')
            observed = cursor.fetchall()
            assert len(observed) == len(expected)
            assert all(tuple(row) == expected[row[0]] for row in observed)
            cursor.execute('SELECT COLUMN_NAME FROM information_schema.columns WHERE table_schema=%s AND table_name=%s ORDER BY ORDINAL_POSITION', (database, 'products'))
            assert [r[0] for r in cursor.fetchall()] == HEADER
            cursor.execute('SHOW INDEX FROM products')
            indexes = cursor.fetchall()
            assert {r[2] for r in indexes} == {'PRIMARY'} | {'idx_' + n for n in INDEXES}
            assert next(r for r in indexes if r[2] == 'PRIMARY')[1] == 0
        connection.commit()
    except Exception:
        connection.rollback()
        raise


def main():
    if not __debug__:
        raise ValueError('OPTIMIZED_MODE_NOT_ALLOWED_FOR_VERIFIED_IMPORT')
    evidence = ROOT / 'docs/verification/evidence/2026-10-09-A02/baseline-import01.json'
    if evidence.exists():
        raise ValueError('NO_RECEIPT_OVERWRITE')
    rows = read_catalog()  # Complete source validation before any DDL.
    credentials = json.load(sys.stdin)
    if set(credentials) != set(ACCOUNTS):
        raise ValueError('ACCOUNT_SET_MISMATCH')
    results = []
    for database in ('thesis_ai_test', 'thesis_ai'):
        writer = connect_local(database + '_writer', credentials[database + '_writer'])
        reader = connect_local(database + '_reader', credentials[database + '_reader'])
        lock_name = database + ':a02:baseline-import'
        locked = False
        try:
            with writer.cursor() as cursor:
                cursor.execute('SELECT GET_LOCK(%s,0)', (lock_name,))
                locked = cursor.fetchone()[0] == 1
                if not locked:
                    raise ValueError('IMPORT_ALREADY_RUNNING')
            create_fresh(writer, database)
            if database.endswith('_test'):
                prove_test_rollback(writer, reader, rows[0])
            insert_and_verify(writer, rows, database)
            reader.rollback()
            with reader.cursor() as cursor:
                cursor.execute('SELECT ' + ','.join('`' + n + '`' for n in HEADER) + ' FROM products')
                expected = {r[0]: r for r in rows}
                persisted = cursor.fetchall()
                assert len(persisted) == 15714 and all(tuple(r) == expected[r[0]] for r in persisted)
            results.append({'database': database, 'count': len(persisted), 'full_39_values_readback': 'PASS',
                            'unique_primary_key': 'PASS', 'indexes': sorted(INDEXES),
                            'rollback_duplicate_reader_write': 'PASS' if database.endswith('_test') else 'TEST_DB_ONLY'})
            print(json.dumps(results[-1]), flush=True)
        finally:
            if locked:
                with writer.cursor() as cursor:
                    cursor.execute('SELECT RELEASE_LOCK(%s)', (lock_name,))
            reader.close()
            writer.close()
    assert hashlib.sha256(CSV.read_bytes()).hexdigest() == CSV_SHA
    receipt = {'recorded_utc': datetime.now(timezone.utc).isoformat(), 'result': 'PASS',
               'dataset_sha256': CSV_SHA, 'columns': HEADER, 'results': results,
               'limits': 'Real MySQL8.0.46, only new products tables in isolated AI DBs. Source USD/IDs/text preserved, optional empty->NULL, exact decimal numerics/JSON text. No replace/drop/aux chat tables/web writes/Qwen/index/science.'}
    evidence.write_text(json.dumps(receipt, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        print(json.dumps({'result': 'FAIL', 'error_type': type(error).__name__,
                          'mysql_error_code': error.args[0] if isinstance(error, pymysql.MySQLError) else None,
                          'limits': 'No raw native error; preserve partial state, inspect before rerun.'}), flush=True)
        sys.exit(1)
