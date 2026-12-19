"""Private old-row fingerprints across additive DDL and bounded rehearsal writes."""
import hashlib
import json
import re

from .clone import MysqlCli
from .session_policy import require

IDENT=re.compile('[A-Za-z_][A-Za-z0-9_]{0,63}')
WEB='thesis_web_aiu07_rehearsal'
# These are the publication state machine; their authorized deltas are reviewed
# by generation/job/proof/revision separately, never treated as business loss.
PUBLICATION={'catalog_generations','generation_products','generation_categories','catalog_sync_jobs',
             'catalog_manifests','catalog_chunks','publication_control','fx_fetch_control'}


def quote(name):
    require(type(name) is str and IDENT.fullmatch(name),'PRESERVATION_IDENTIFIER')
    return '`'+name+'`'


def read_spec(cli):
    raw=cli.sql("SELECT JSON_ARRAY(TABLE_NAME,COLUMN_NAME,COLUMN_KEY,ORDINAL_POSITION) FROM information_schema.COLUMNS "
                "WHERE TABLE_SCHEMA='thesis_web_aiu07_rehearsal' ORDER BY TABLE_NAME,ORDINAL_POSITION;\n")
    tables={}
    for line in raw.splitlines():
        table,column,key,position=json.loads(line)
        if table in PUBLICATION or table=='flyway_schema_history':continue
        quote(table);quote(column)
        spec=tables.setdefault(table,dict(columns=[],primary=[]))
        spec['columns'].append(column)
        if key=='PRI':spec['primary'].append(column)
    require(tables and all(t['primary'] for t in tables.values()),'PRESERVATION_PRIMARY_KEY_REQUIRED')
    for table,spec in tables.items():
        keys=','.join(quote(c) for c in spec['primary'])
        maximum=cli.sql('SELECT JSON_ARRAY('+keys+') FROM `'+WEB+'`.'+quote(table)+' ORDER BY '+
                        ','.join(quote(c)+' DESC' for c in spec['primary'])+' LIMIT 1;\n').strip()
        spec['maximum']=json.loads(maximum) if maximum else None
    return tables


def snapshot(cli,specs,resources=None):
    if resources is None and hasattr(cli,'sql_blocks'):
        from .copy_resources import CopyResources
        resources=CopyResources()
    result={}
    for table,spec in specs.items():
        name=quote(table);keys=[quote(c) for c in spec['primary']]
        if spec['maximum'] is None:
            result[table]=dict(rows=0,sha256=hashlib.sha256(b'').hexdigest());continue
        require(len(keys)==len(spec['maximum']),'PRESERVATION_KEY_SHAPE')
        # Hex UTF8 constants preserve apostrophes/backslashes without SQL-mode
        # assumptions. MySQL compares them using the actual typed PK columns.
        maximum=['CONVERT(0x'+str(v).encode('utf-8').hex()+' USING utf8mb4)' for v in spec['maximum']]
        where='('+','.join(keys)+')<=('+','.join(maximum)+')'
        selected=','.join('IF('+quote(c)+' IS NULL,NULL,HEX(CAST('+quote(c)+' AS BINARY)))' for c in spec['columns'])
        sql='SET SESSION time_zone="+00:00";\nSTART TRANSACTION READ ONLY;\nSELECT JSON_ARRAY('+selected+') '
        sql+='FROM `'+WEB+'`.'+name+' WHERE '+where+' ORDER BY '+','.join(keys)+';\nCOMMIT;\n'
        blocks=cli.sql_blocks(sql,resources) if resources is not None else [cli.sql(sql)]
        digest=hashlib.sha256();count=0;last=b''
        for raw in blocks:
            digest.update(raw);count+=raw.count(b'\n');last=raw[-1:]
        if last and last!=b'\n':count+=1
        result[table]=dict(rows=count,sha256=digest.hexdigest())
    return result


def verify_old_rows(cli,baseline):
    current=snapshot(cli,baseline['specs'])
    require(current==baseline['rows'],'PRESERVATION_OLD_ROWS_CHANGED')
    return dict(status='OLD_BUSINESS_ROWS_PASS',tables=len(current),
                limits='Old PK prefix/common columns. New rows and catalog/control/FX deltas require separate review.')
