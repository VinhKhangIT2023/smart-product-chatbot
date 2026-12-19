"""Exact-identity TLS connections and explicit setup for approved staging only."""
import hashlib
import pymysql
from src.local_mysql import LocalPinnedContext, SERVER_UUID
from src.catalog_validation import require
from src.catalog_store import CatalogStore, DDL, SCHEMA_SIGNATURE
from src.catalog_control import CatalogControl, DDL as CONTROL_DDL, SIGNATURE

AI_DB = 'thesis_ai_aiu_staging'
WEB_DB = 'thesis_web_aiu_staging'
ACCOUNTS = {AI_DB+'_'+role:AI_DB for role in ('reader','writer','migrator')}
ACCOUNTS.update({WEB_DB+'_'+role:WEB_DB for role in ('app','migrator')})


def connect(account, password):
    require(account in ACCOUNTS, 'CATALOG_STAGING_ACCOUNT_INVALID')
    connection = pymysql.connect(host='localhost',port=3306,user=account,password=password,
        database=ACCOUNTS[account],charset='utf8mb4',autocommit=False,connect_timeout=5,read_timeout=30,
        write_timeout=30,ssl=LocalPinnedContext())
    try:
        with connection.cursor() as cursor:
            cursor.execute('SELECT VERSION(),@@server_uuid,DATABASE(),CURRENT_USER()')
            require(cursor.fetchone() == ('8.0.46',SERVER_UUID,ACCOUNTS[account],account+'@localhost'), 'CATALOG_STAGING_IDENTITY_MISMATCH')
        return connection
    except Exception:
        connection.close(); raise


def setup(store):
    # Never patch the demo setup allowlist or run old launchers against staging.
    with store.transaction() as cursor:
        cursor.execute('SELECT DATABASE() db,CURRENT_USER() account')
        require(cursor.fetchone() == dict(db=AI_DB,account=AI_DB+'_migrator@localhost'), 'CATALOG_STAGING_DDL_TARGET_INVALID')
        cursor.execute('SHOW TABLES')
        require(not cursor.fetchall(), 'CATALOG_STAGING_NOT_EMPTY_INSPECT_FIRST')
        for statement in DDL: cursor.execute(statement)
        cursor.execute('INSERT INTO ai_catalog_schema(id,signature,ddl_fingerprint) VALUES(1,%s,%s)',(SCHEMA_SIGNATURE,CatalogStore._ddl_fingerprint(cursor)))
        for statement in CONTROL_DDL: cursor.execute(statement)
        cursor.execute('INSERT INTO ai_generation_control(id,active_version,manifest_sha256,revision) VALUES(1,NULL,NULL,0)')
        cursor.execute('INSERT INTO ai_catalog_schema(id,signature,ddl_fingerprint) VALUES(2,%s,%s)',(SIGNATURE,CatalogControl._fingerprint(cursor)))
    CatalogControl(store).verify_schema()
