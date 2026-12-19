"""MySQL generation storage; raw snapshots are authoritative and never updated.

Only this service's verified AI schema is used. DDL is an explicit setup action,
not a side effect of importing the module or handling a catalog request.
"""
from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import json

import pymysql

from .catalog_validation import (
    CatalogInvalid, MAX_BODY, integer, raw_json, require, uuid,
    validate_chunk, validate_manifest, validate_product,
)

MAX_TOTAL = 256 * 1024 * 1024
DDL = (
    """CREATE TABLE ai_catalog_schema (
      id TINYINT NOT NULL PRIMARY KEY,
      signature CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
      ddl_fingerprint CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
    ) ENGINE=InnoDB""",
    """CREATE TABLE ai_catalog_generations (
      version CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
      job_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
      parent_version CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
      manifest_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
      manifest_body MEDIUMBLOB NOT NULL,
      state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
      error_code VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NULL,
      proof_body MEDIUMBLOB NULL,
      received_bytes BIGINT UNSIGNED NOT NULL,
      created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
    ) ENGINE=InnoDB""",
    """CREATE TABLE ai_catalog_chunks (
      version CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
      number INT UNSIGNED NOT NULL,
      sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
      body MEDIUMBLOB NOT NULL, product_count INT UNSIGNED NOT NULL,
      PRIMARY KEY(version,number),
      FOREIGN KEY(version) REFERENCES ai_catalog_generations(version)
    ) ENGINE=InnoDB""",
    """CREATE TABLE ai_catalog_products (
      version CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
      product_id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
      chunk_number INT UNSIGNED NOT NULL,
      category_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
      content_revision BIGINT NOT NULL, sellable BOOLEAN NOT NULL,
      pricing_mode VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
      effective_price_vnd DECIMAL(20,0) NULL,
      document MEDIUMBLOB NOT NULL,
      PRIMARY KEY(version,product_id),
      FOREIGN KEY(version,chunk_number) REFERENCES ai_catalog_chunks(version,number),
      INDEX eligible_price(version,sellable,pricing_mode,effective_price_vnd),
      INDEX category_membership(version,category_id)
    ) ENGINE=InnoDB""",
)
TABLES = ('ai_catalog_schema', 'ai_catalog_generations', 'ai_catalog_chunks', 'ai_catalog_products')
SCHEMA_SIGNATURE = hashlib.sha256('\n'.join(DDL).encode('ascii')).hexdigest()


def utc_now():
    return datetime.now(timezone.utc)


def encoded(value):
    return json.dumps(value, ensure_ascii=False, separators=(',', ':'), allow_nan=False).encode('utf-8')


class CatalogConflict(CatalogInvalid):
    pass


class CatalogMissing(CatalogInvalid):
    pass


class CatalogStore:
    def __init__(self, connect, clock=utc_now):
        self.connect = connect
        self.clock = clock

    @contextmanager
    def transaction(self):
        connection = self.connect()
        try:
            # Clear the identity-check read performed by connect_local, then
            # pin isolation explicitly rather than assuming a server default.
            connection.rollback()
            with connection.cursor() as isolation:
                isolation.execute('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ')
            connection.begin()
            with connection.cursor(pymysql.cursors.DictCursor) as cursor:
                yield cursor
            connection.commit()
        except Exception:
            connection.rollback()
            raise
        finally:
            connection.close()

    def initialize_schema(self):
        # MySQL DDL is not transactional. A partial setup is retained and
        # requires inspection; it is never repaired by deleting/replacing.
        with self.transaction() as cursor:
            cursor.execute("SELECT DATABASE() db,CURRENT_USER() account")
            target = cursor.fetchone()
            require(target['db'] in ('thesis_ai', 'thesis_ai_test') and
                    target['account'] == target['db'] + '_writer@localhost', 'CATALOG_DDL_TARGET_INVALID')
            cursor.execute("SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name LIKE 'ai_catalog_%'")
            names = {r['TABLE_NAME'] if 'TABLE_NAME' in r else r['table_name'] for r in cursor.fetchall()}
            if names:
                require(names == set(TABLES), 'CATALOG_PARTIAL_OR_UNKNOWN_SCHEMA')
                cursor.execute('SELECT id FROM ai_catalog_schema ORDER BY id')
                require([r['id'] for r in cursor.fetchall()] in ([1], [1, 2]), 'CATALOG_UNKNOWN_MIGRATION')
                cursor.execute('SELECT id,signature,ddl_fingerprint FROM ai_catalog_schema WHERE id=1')
                require(cursor.fetchall() == [{'id': 1, 'signature': SCHEMA_SIGNATURE, 'ddl_fingerprint': self._ddl_fingerprint(cursor)}], 'CATALOG_SCHEMA_SIGNATURE_MISMATCH')
                return False
            for statement in DDL: cursor.execute(statement)
            cursor.execute('INSERT INTO ai_catalog_schema(id,signature,ddl_fingerprint) VALUES(1,%s,%s)', (SCHEMA_SIGNATURE, self._ddl_fingerprint(cursor)))
            return True

    @staticmethod
    def _ddl_fingerprint(cursor):
        digest = hashlib.sha256()
        for table in TABLES:
            cursor.execute('SHOW CREATE TABLE ' + table)  # Fixed allowlist only.
            digest.update(cursor.fetchone()['Create Table'].encode('utf-8'))
        return digest.hexdigest()

    @staticmethod
    def _generation(cursor, version, lock=False):
        uuid(version)
        cursor.execute('SELECT * FROM ai_catalog_generations WHERE version=%s' + (' FOR UPDATE' if lock else ''), (version,))
        row = cursor.fetchone()
        if row is None: raise CatalogMissing('CATALOG_GENERATION_NOT_FOUND')
        require(hashlib.sha256(row['manifest_body']).hexdigest() == row['manifest_sha256'], 'CATALOG_STORED_MANIFEST_CORRUPT')
        return row

    def receive_manifest(self, version, body):
        uuid(version)
        manifest = validate_manifest(body, self.clock())
        require(manifest.parent_version != version, 'CATALOG_PARENT_IS_SELF')
        try:
            with self.transaction() as cursor:
                cursor.execute('SELECT manifest_sha256,job_id,state FROM ai_catalog_generations WHERE version=%s FOR UPDATE', (version,))
                previous = cursor.fetchone()
                if previous is not None:
                    if previous['manifest_sha256'] != manifest.sha256 or previous['job_id'] != manifest.job_id:
                        raise CatalogConflict('CATALOG_MANIFEST_CONFLICT')
                    return previous['state']
                cursor.execute('INSERT INTO ai_catalog_generations(version,job_id,parent_version,manifest_sha256,manifest_body,state,received_bytes) VALUES(%s,%s,%s,%s,%s,%s,%s)',
                               (version, manifest.job_id, manifest.parent_version, manifest.sha256, body, 'ACCEPTED', len(body)))
                return 'ACCEPTED'
        except pymysql.err.IntegrityError:
            # Unique version/job races are retriable using a new read; never
            # overwrite the winner or return native SQL text.
            with self.transaction() as cursor:
                cursor.execute('SELECT manifest_sha256,job_id,state FROM ai_catalog_generations WHERE version=%s', (version,))
                row = cursor.fetchone()
                if row and row['manifest_sha256'] == manifest.sha256 and row['job_id'] == manifest.job_id:
                    return row['state']
            raise CatalogConflict('CATALOG_JOB_OR_MANIFEST_CONFLICT') from None

    def receive_chunk(self, version, number, body):
        try:
            with self.transaction() as cursor:
                row = self._generation(cursor, version, lock=True)
                manifest = validate_manifest(row['manifest_body'], self.clock())
                integer(number, 0, len(manifest.chunks) - 1)
                cursor.execute('SELECT sha256,body FROM ai_catalog_chunks WHERE version=%s AND number=%s', (version, number))
                previous = cursor.fetchone()
                if previous is not None:
                    if previous['sha256'] != manifest.chunks[number] or previous['body'] != body:
                        raise CatalogConflict('CATALOG_CHUNK_CONFLICT')
                    return False
                products = validate_chunk(body, number, manifest)
                require(row['state'] in ('ACCEPTED', 'UPLOADING'), 'CATALOG_UPLOAD_STATE_INVALID')
                require(row['received_bytes'] + len(body) <= MAX_TOTAL, 'CATALOG_TOTAL_SIZE_LIMIT')
                cursor.execute('SELECT COUNT(*) count FROM ai_catalog_products WHERE version=%s', (version,))
                require(cursor.fetchone()['count'] + len(products) <= manifest.product_count, 'CATALOG_TOTAL_PRODUCT_COUNT_INVALID')
                cursor.execute('INSERT INTO ai_catalog_chunks(version,number,sha256,body,product_count) VALUES(%s,%s,%s,%s,%s)',
                               (version, number, manifest.chunks[number], body, len(products)))
                source_products = raw_json(body)['products']
                cursor.executemany('INSERT INTO ai_catalog_products(version,product_id,chunk_number,category_id,content_revision,sellable,pricing_mode,effective_price_vnd,document) VALUES(%s,%s,%s,%s,%s,%s,%s,%s,%s)',
                                   [(version, p.id, number, p.category_id, p.revision, p.sellable, p.pricing_mode, p.price_vnd, encoded(source))
                                    for p, source in zip(products, source_products, strict=True)])
                cursor.execute("UPDATE ai_catalog_generations SET state='UPLOADING',received_bytes=received_bytes+%s WHERE version=%s", (len(body), version))
                return True
        except pymysql.err.IntegrityError:
            raise CatalogConflict('CATALOG_CROSS_CHUNK_ID_CONFLICT') from None

    def snapshot(self, version, *, complete=True):
        # Same repeatable-read transaction sees raw chunks and SQL projection
        # at one point; preparation never reads a partially committed chunk.
        with self.transaction() as cursor:
            row = self._generation(cursor, version)
            manifest = validate_manifest(row['manifest_body'], self.clock())
            cursor.execute('SELECT number,sha256,body,product_count FROM ai_catalog_chunks WHERE version=%s ORDER BY number', (version,))
            chunks = cursor.fetchall()
            if complete: require(len(chunks) == len(manifest.chunks), 'CATALOG_CHUNKS_INCOMPLETE')
            from_raw = {}
            documents = {}
            total = len(row['manifest_body'])
            for chunk in chunks:
                integer(chunk['number'], 0, len(manifest.chunks) - 1)
                require(chunk['sha256'] == manifest.chunks[chunk['number']], 'CATALOG_STORED_CHUNK_CORRUPT')
                products = validate_chunk(chunk['body'], chunk['number'], manifest)
                require(len(products) == chunk['product_count'], 'CATALOG_STORED_CHUNK_COUNT_MISMATCH')
                total += len(chunk['body'])
                for p, document in zip(products, raw_json(chunk['body'])['products'], strict=True):
                    require(p.id not in from_raw, 'CATALOG_CROSS_CHUNK_ID_CONFLICT')
                    from_raw[p.id] = p
                    documents[p.id] = (chunk['number'], document)
            require(total == row['received_bytes'] and total <= MAX_TOTAL, 'CATALOG_STORED_TOTAL_SIZE_MISMATCH')
            cursor.execute('SELECT product_id,chunk_number,category_id,content_revision,sellable,pricing_mode,effective_price_vnd,document FROM ai_catalog_products WHERE version=%s ORDER BY product_id', (version,))
            projection = cursor.fetchall()
            require(len(projection) == len(from_raw), 'CATALOG_SQL_ID_COVERAGE_MISMATCH')
            checked = []
            for item in projection:
                document = raw_json(item['document'], limit=MAX_BODY)
                p = validate_product(document, manifest)
                require(p == from_raw.get(item['product_id']) and
                        documents.get(p.id) == (item['chunk_number'], document) and
                        (p.category_id, p.revision, p.sellable, p.pricing_mode, p.price_vnd) ==
                        (item['category_id'], item['content_revision'], bool(item['sellable']), item['pricing_mode'], item['effective_price_vnd']),
                        'CATALOG_SQL_PROJECTION_MISMATCH')
                checked.append(p)
            if complete: require(len(checked) == manifest.product_count, 'CATALOG_TOTAL_PRODUCT_COUNT_INVALID')
            return manifest, tuple(checked)

    def status(self, version):
        with self.transaction() as cursor:
            row = self._generation(cursor, version)
            return dict(version=version, job_id=row['job_id'], state=row['state'], manifest_sha256=row['manifest_sha256'],
                        proof=raw_json(row['proof_body']) if row['proof_body'] else None,
                        error=dict(code=row['error_code'], message='Không thể chuẩn bị bản danh mục này.') if row['error_code'] else None)
