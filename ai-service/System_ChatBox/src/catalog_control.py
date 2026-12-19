"""Durable prepare leases and a single CAS publication pointer in the AI DB.

Setup is explicit. Expensive artifact work runs outside SQL transactions;
lease fencing rejects an old worker even if its build later completes.
"""
from contextlib import contextmanager
from dataclasses import dataclass
import hashlib
import re
from uuid import uuid4

from .catalog_store import CatalogConflict, CatalogStore
from .catalog_validation import CatalogInvalid, fields, raw_json, require, uuid

DDL = (
    """CREATE TABLE ai_generation_control (
      id TINYINT NOT NULL PRIMARY KEY,
      active_version CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
      manifest_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
      revision BIGINT UNSIGNED NOT NULL,
      FOREIGN KEY(active_version) REFERENCES ai_catalog_generations(version)
    ) ENGINE=InnoDB""",
    """CREATE TABLE ai_generation_preparations (
      version CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
      lease_owner CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
      lease_until DATETIME(6) NULL,
      attempt CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
      attempts INT UNSIGNED NOT NULL,
      FOREIGN KEY(version) REFERENCES ai_catalog_generations(version)
    ) ENGINE=InnoDB""",
)
TABLES = ('ai_generation_control', 'ai_generation_preparations')
SIGNATURE = hashlib.sha256('\n'.join(DDL).encode('ascii')).hexdigest()
LEASE_SECONDS = 90
MAX_RESPONSE = 1024 * 1024


def hash_value(value):
    require(isinstance(value, str) and re.fullmatch('[a-f0-9]{64}', value) is not None,
            'CATALOG_HASH_INVALID')
    return value


def command(body, *, activation=False):
    value = raw_json(body, limit=4096)
    names = ('job_id', 'manifest_sha256', 'expected_active_version') if activation else ('job_id', 'manifest_sha256')
    fields(value, names)
    uuid(value['job_id']); hash_value(value['manifest_sha256'])
    if activation: uuid(value['expected_active_version'], nullable=True)
    return value


@dataclass(frozen=True)
class Preparation:
    version: str
    owner: str
    attempt: str


class CatalogControl:
    def __init__(self, store: CatalogStore):
        self.store = store

    @staticmethod
    def _fingerprint(cursor):
        digest = hashlib.sha256()
        for table in TABLES:
            cursor.execute('SHOW CREATE TABLE ' + table)
            digest.update(cursor.fetchone()['Create Table'].encode('utf-8'))
        return digest.hexdigest()

    def _verify_schema(self, cursor):
        cursor.execute("SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name LIKE 'ai_generation_%'")
        names = {r.get('TABLE_NAME', r.get('table_name')) for r in cursor.fetchall()}
        require(names == set(TABLES), 'CATALOG_CONTROL_PARTIAL_OR_UNKNOWN_SCHEMA')
        cursor.execute('SELECT signature,ddl_fingerprint FROM ai_catalog_schema WHERE id=2')
        require(cursor.fetchone() == dict(signature=SIGNATURE, ddl_fingerprint=self._fingerprint(cursor)),
                'CATALOG_CONTROL_SCHEMA_MISMATCH')
        cursor.execute('SELECT * FROM ai_generation_control ORDER BY id')
        rows = cursor.fetchall()
        require(len(rows) == 1 and rows[0]['id'] == 1, 'CATALOG_CONTROL_ROW_INVALID')
        require((rows[0]['active_version'] is None) == (rows[0]['manifest_sha256'] is None),
                'CATALOG_CONTROL_POINTER_INVALID')

    def verify_schema(self):
        # Startup performs reads only, including old migration fingerprints.
        from .catalog_store import SCHEMA_SIGNATURE
        with self.store.transaction() as cursor:
            cursor.execute('SELECT id,signature,ddl_fingerprint FROM ai_catalog_schema ORDER BY id')
            rows = cursor.fetchall()
            require([r['id'] for r in rows] == [1, 2] and rows[0] ==
                    dict(id=1, signature=SCHEMA_SIGNATURE, ddl_fingerprint=self.store._ddl_fingerprint(cursor)),
                    'CATALOG_SCHEMA_SIGNATURE_MISMATCH')
            self._verify_schema(cursor)

    def initialize_schema(self):
        # DDL auto-commits in MySQL; partial setup is retained, never repaired
        # by dropping tables. Existing catalog rows and marker1 remain intact.
        self.store.initialize_schema()
        with self.store.transaction() as cursor:
            cursor.execute('SELECT DATABASE() db,CURRENT_USER() account')
            target = cursor.fetchone()
            require(target['db'] in ('thesis_ai', 'thesis_ai_test') and
                    target['account'] == target['db'] + '_writer@localhost', 'CATALOG_DDL_TARGET_INVALID')
            cursor.execute("SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name LIKE 'ai_generation_%'")
            names = {r.get('TABLE_NAME', r.get('table_name')) for r in cursor.fetchall()}
            cursor.execute('SELECT id FROM ai_catalog_schema WHERE id=2')
            marker = cursor.fetchone()
            if names or marker:
                self._verify_schema(cursor)
                return False
            for statement in DDL: cursor.execute(statement)
            cursor.execute('INSERT INTO ai_generation_control(id,active_version,manifest_sha256,revision) VALUES(1,NULL,NULL,0)')
            cursor.execute('INSERT INTO ai_catalog_schema(id,signature,ddl_fingerprint) VALUES(2,%s,%s)',
                           (SIGNATURE, self._fingerprint(cursor)))
            return True

    @staticmethod
    def _identity(row, job_id, manifest_sha256):
        uuid(job_id); hash_value(manifest_sha256)
        if (row['job_id'], row['manifest_sha256']) != (job_id, manifest_sha256):
            raise CatalogConflict('CATALOG_JOB_OR_MANIFEST_CONFLICT')

    @staticmethod
    def _pointer(cursor, lock=False):
        cursor.execute('SELECT * FROM ai_generation_control WHERE id=1' + (' FOR UPDATE' if lock else ''))
        row = cursor.fetchone()
        require(row is not None, 'CATALOG_CONTROL_ROW_MISSING')
        return row

    def pointer(self):
        with self.store.transaction() as cursor:
            return self._pointer(cursor)

    def prepare(self, version, job_id, manifest_sha256):
        # Full immutable snapshot validation precedes the short write lock.
        self.store.snapshot(version)
        with self.store.transaction() as cursor:
            row = self.store._generation(cursor, version, lock=True)
            self._identity(row, job_id, manifest_sha256)
            if row['state'] in ('PREPARING', 'READY', 'ACTIVE', 'FAILED'):
                return row['state'], False
            if row['state'] not in ('ACCEPTED', 'UPLOADING'):
                raise CatalogConflict('CATALOG_PREPARE_STATE_INVALID')
            cursor.execute('INSERT INTO ai_generation_preparations(version,attempts) VALUES(%s,0)', (version,))
            cursor.execute("UPDATE ai_catalog_generations SET state='PREPARING',error_code=NULL WHERE version=%s", (version,))
            return 'PREPARING', True

    def retry_failed(self, version, job_id, manifest_sha256):
        # Operator-only local command after fixing a build dependency. HTTP
        # prepare retries never silently restart a FAILED build indefinitely.
        self.store.snapshot(version)
        with self.store.transaction() as cursor:
            row=self.store._generation(cursor,version,lock=True)
            self._identity(row,job_id,manifest_sha256)
            if row['state']!='FAILED':raise CatalogConflict('CATALOG_RETRY_REQUIRES_FAILED')
            cursor.execute('SELECT lease_owner,lease_until FROM ai_generation_preparations WHERE version=%s FOR UPDATE',(version,))
            preparation=cursor.fetchone()
            require(preparation is not None and preparation['lease_owner'] is None and preparation['lease_until'] is None,
                    'CATALOG_FAILED_LEASE_NOT_RELEASED')
            cursor.execute("UPDATE ai_catalog_generations SET state='PREPARING',error_code=NULL,proof_body=NULL WHERE version=%s",(version,))
            return 'PREPARING'

    @contextmanager
    def build_lock(self):
        # A named MySQL session lock serializes builds across local processes;
        # it does not hold a SQL transaction while running model/index work.
        connection = self.store.connect()
        acquired = False
        try:
            connection.rollback()
            with connection.cursor() as cursor:
                cursor.execute("SELECT GET_LOCK(CONCAT(DATABASE(), ':catalog-build'),0)")
                acquired = cursor.fetchone()[0] == 1
            yield acquired
        finally:
            try:
                if acquired:
                    with connection.cursor() as cursor:
                        cursor.execute("SELECT RELEASE_LOCK(CONCAT(DATABASE(), ':catalog-build'))")
            finally: connection.close()

    def claim_next(self):
        # Only called while holding build_lock. Clock/expiry use MySQL UTC,
        # rather than a workstation clock or a test-time pricing clock.
        with self.store.transaction() as cursor:
            self._pointer(cursor, lock=True)
            # A build connection can disappear while its worker's heartbeat
            # connection remains alive. The durable live lease still blocks
            # another generation, even when GET_LOCK has been released.
            cursor.execute("""SELECT p.version FROM ai_generation_preparations p
              JOIN ai_catalog_generations g ON g.version=p.version
              WHERE g.state='PREPARING' AND p.lease_until>UTC_TIMESTAMP(6)
              LIMIT 1 FOR UPDATE""")
            if cursor.fetchone() is not None: return None
            cursor.execute("""SELECT p.version FROM ai_generation_preparations p
              JOIN ai_catalog_generations g ON g.version=p.version
              WHERE g.state='PREPARING' AND (p.lease_until IS NULL OR p.lease_until<=UTC_TIMESTAMP(6))
              ORDER BY g.created_at,p.version LIMIT 1 FOR UPDATE""")
            row = cursor.fetchone()
            if row is None: return None
            claim = Preparation(row['version'], str(uuid4()), str(uuid4()))
            cursor.execute('UPDATE ai_generation_preparations SET lease_owner=%s,lease_until=TIMESTAMPADD(SECOND,%s,UTC_TIMESTAMP(6)),attempt=%s,attempts=attempts+1 WHERE version=%s',
                           (claim.owner, LEASE_SECONDS, claim.attempt, claim.version))
            return claim

    @staticmethod
    def _fence(cursor, claim):
        cursor.execute('SELECT lease_owner,attempt,lease_until>UTC_TIMESTAMP(6) alive FROM ai_generation_preparations WHERE version=%s FOR UPDATE', (claim.version,))
        row = cursor.fetchone()
        if row is None or (row['lease_owner'], row['attempt'], bool(row['alive'])) != (claim.owner, claim.attempt, True):
            raise CatalogConflict('CATALOG_PREPARE_LEASE_LOST')

    def heartbeat(self, claim):
        with self.store.transaction() as cursor:
            self.store._generation(cursor, claim.version, lock=True)
            self._fence(cursor, claim)
            cursor.execute('UPDATE ai_generation_preparations SET lease_until=TIMESTAMPADD(SECOND,%s,UTC_TIMESTAMP(6)) WHERE version=%s', (LEASE_SECONDS, claim.version))

    def finish(self, claim, proof_body=None, *, failed=False):
        # The worker must perform full artifact verification before calling
        # finish. The database also binds its result to this exact lease/job.
        proof = None if failed else raw_json(proof_body, limit=MAX_RESPONSE-2048)
        with self.store.transaction() as cursor:
            row = self.store._generation(cursor, claim.version, lock=True)
            self._fence(cursor, claim)
            require(row['state'] == 'PREPARING', 'CATALOG_PREPARE_STATE_INVALID')
            if proof is not None:
                require((proof.get('version'), proof.get('job_id'), proof.get('manifest_sha256')) ==
                        (claim.version, row['job_id'], row['manifest_sha256']), 'CATALOG_PROOF_BINDING_MISMATCH')
                for name in ('products', 'categories'):
                    component = proof.get('product_index' if name == 'products' else 'category_index', {})
                    require(component.get('ref') == f'catalog:{claim.version}/{claim.attempt}/{name}', 'CATALOG_INDEX_REFERENCE_MISMATCH')
            cursor.execute('UPDATE ai_catalog_generations SET state=%s,proof_body=%s,error_code=%s WHERE version=%s',
                           ('FAILED' if failed else 'READY', None if failed else proof_body,
                            'CATALOG_PREPARATION_FAILED' if failed else None, claim.version))
            cursor.execute('UPDATE ai_generation_preparations SET lease_owner=NULL,lease_until=NULL WHERE version=%s', (claim.version,))

    def proof_record(self, version):
        with self.store.transaction() as cursor:
            row = self.store._generation(cursor, version)
            if row['state'] not in ('READY', 'ACTIVE') or row['proof_body'] is None:
                raise CatalogConflict('CATALOG_GENERATION_NOT_READY')
            cursor.execute('SELECT attempt FROM ai_generation_preparations WHERE version=%s', (version,))
            preparation = cursor.fetchone()
            require(preparation is not None and preparation['attempt'] is not None, 'CATALOG_ARTIFACT_REFERENCE_MISSING')
            return row, preparation['attempt']

    def activate(self, version, job_id, manifest_sha256, expected, verify):
        uuid(version); uuid(expected, nullable=True)
        # Verify outside the publication lock, then check exact bytes/state
        # again inside CAS. A stale verifier cannot authorize a changed proof.
        checked, attempt = self.proof_record(version)
        self._identity(checked, job_id, manifest_sha256)
        verify(version, attempt, checked['proof_body'])
        with self.store.transaction() as cursor:
            pointer = self._pointer(cursor, lock=True)
            row = self.store._generation(cursor, version, lock=True)
            self._identity(row, job_id, manifest_sha256)
            require(row['proof_body'] == checked['proof_body'] and row['state'] in ('READY', 'ACTIVE'),
                    'CATALOG_VERIFIED_PROOF_CHANGED')
            if pointer['active_version'] == version:
                require(pointer['manifest_sha256'] == manifest_sha256, 'CATALOG_ACTIVE_HASH_MISMATCH')
                return pointer
            if pointer['active_version'] != expected:
                raise CatalogConflict('CATALOG_ACTIVE_POINTER_CONFLICT')
            if row['state'] == 'READY' and row['parent_version'] != pointer['active_version']:
                raise CatalogConflict('CATALOG_PARENT_VERSION_CONFLICT')
            cursor.execute('UPDATE ai_generation_control SET active_version=%s,manifest_sha256=%s,revision=revision+1 WHERE id=1', (version, manifest_sha256))
            cursor.execute("UPDATE ai_catalog_generations SET state='ACTIVE' WHERE version=%s", (version,))
            return self._pointer(cursor)
