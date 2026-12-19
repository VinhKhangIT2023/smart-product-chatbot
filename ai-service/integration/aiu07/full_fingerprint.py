"""Full SHA256 row readback on the server; transmit hashes, never full values."""
import hashlib
import json
import re

from .clone_sql import TARGETS
from .preservation import quote
from .session_policy import require


def fingerprint(cli,databases,resources):
    require(tuple(databases) in (tuple(TARGETS),tuple(TARGETS.values())),'COPY_FINGERPRINT_DATABASE_SCOPE')
    cli.resources=resources
    mapping={s:s for s in TARGETS} if tuple(databases)==tuple(TARGETS) else {v:k for k,v in TARGETS.items()}
    output={}
    for database in databases:
        db=quote(database)
        metadata=cli.sql("SELECT JSON_ARRAY(TABLE_NAME,COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,COLUMN_DEFAULT,EXTRA,COLLATION_NAME,COLUMN_KEY) "
            "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='"+database+"' ORDER BY TABLE_NAME,ORDINAL_POSITION;\n")
        tables={}
        for raw in metadata.splitlines():
            row=json.loads(raw);table,column=row[:2];quote(table);quote(column)
            tables.setdefault(table,[]).append(row[1:])
        require(tables,'COPY_FINGERPRINT_TABLES_MISSING')
        for table,columns in tables.items():
            resources.guard();keys=[quote(r[0]) for r in columns if r[-1]=='PRI']
            require(keys,'COPY_FINGERPRINT_PRIMARY_KEY_REQUIRED')
            values=','.join('IF('+quote(r[0])+' IS NULL,NULL,HEX(CAST('+quote(r[0])+' AS BINARY)))' for r in columns)
            sql='SET SESSION time_zone="+00:00";\nSET TRANSACTION READ ONLY;\nSTART TRANSACTION WITH CONSISTENT SNAPSHOT;\n'
            sql+='SELECT SHA2(CAST(JSON_ARRAY('+values+') AS CHAR CHARACTER SET utf8mb4),256) FROM '+db+'.'+quote(table)+' ORDER BY '+','.join(keys)+';\nCOMMIT;\n'
            digest=hashlib.sha256();count=0
            from .stream_backup import lines
            for raw in lines(cli.sql_blocks(sql,resources),maximum=128):
                normalized=raw.strip()
                require(re.fullmatch(b'[a-f0-9]{64}',normalized),'COPY_SERVER_ROW_DIGEST_INVALID')
                digest.update(normalized+b'\n');count+=1
            key=mapping[database]+'.'+table
            output[key]=dict(columns=columns,rows=count,sha256=digest.hexdigest())
    return output


def source_ddl(cli):
    """Original schemas only. Detect structural drift without another huge dump."""
    result={}
    for db in TARGETS:
        names=cli.sql("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='"+db+"' ORDER BY TABLE_NAME;\n")
        for raw in names.splitlines():
            table=raw.decode();quote(table)
            body=cli.sql('SHOW CREATE TABLE '+quote(db)+'.'+quote(table)+';\n')
            result[db+'.'+table]=hashlib.sha256(body).hexdigest()
    return result
