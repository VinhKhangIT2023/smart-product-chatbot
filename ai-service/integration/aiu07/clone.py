"""Encrypted backup and exclusive clone, with no restore-to-demo operation."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import threading

from aiu06 import authorization as auth
from .clone_sql import rewrite_lines,TARGETS
from . import stream_backup
from .session_policy import require

ROOT=auth.AI/'tmp/aiu07/private/copies'
BIN=Path('C:/Program Files/MySQL/MySQL Server 8.0/bin')
LOGIN=Path('C:/Users/Trung/AppData/Local/ThesisWebPlatform/mysql-provision.cnf')
CA=Path('C:/Users/Trung/AppData/Local/ThesisWebPlatform/mysql-tls-public/ca.pem')
LIMIT=8*1024**2  # Metadata only; dataset bytes always use bounded native streams.


def capture(argv,*,data=None,timeout=600,limit=LIMIT):
    """Bound both pipes in memory, including a noisy failed vendor process."""
    keep={k:v for k,v in os.environ.items() if k.upper() in {'SYSTEMROOT','WINDIR','COMSPEC','PATHEXT','TEMP','TMP'}}
    keep['MYSQL_TEST_LOGIN_FILE']=str(LOGIN)
    process=subprocess.Popen(argv,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,
                             env=keep,creationflags=subprocess.CREATE_NO_WINDOW if os.name=='nt' else 0)
    results=[bytearray(),bytearray()];overflow=threading.Event();errors=[]
    def read(index,pipe):
        try:
            while True:
                block=pipe.read(65536)
                if not block:return
                if len(results[index])+len(block)>limit:
                    overflow.set();process.kill();return  # Own process handle only.
                results[index].extend(block)
        except Exception:errors.append(True)
    def write():
        try:
            if data is not None:process.stdin.write(data);process.stdin.flush()
        except Exception:errors.append(True)
        finally:process.stdin.close()
    workers=[threading.Thread(target=read,args=(i,p)) for i,p in enumerate((process.stdout,process.stderr))]
    workers.append(threading.Thread(target=write))
    for t in workers:t.start()
    try:process.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        process.kill();process.wait(timeout=10);errors.append(True)
    finally:
        for t in workers:t.join(timeout=10)
        process.stdout.close();process.stderr.close()
    require(not any(t.is_alive() for t in workers) and not overflow.is_set() and not errors and
            process.returncode==0,'CLONE_VENDOR_PROCESS_FAILED')
    return bytes(results[0])  # Never expose native stderr or SQL/customer bytes.


class MysqlCli:
    def args(self,exe):
        result=[str(BIN/exe),'--no-defaults','--login-path=thesis-provision','--protocol=TCP','--host=localhost','--port=3306',
                '--ssl-mode=VERIFY_CA','--ssl-ca='+str(CA),'--default-character-set=utf8mb4']
        # mysqldump 8.0.46 has no connect-timeout option. capture() bounds its
        # entire owned process; mysql.exe additionally supports connect-timeout.
        return result+(['--connect-timeout=5'] if exe=='mysql.exe' else [])

    def sql(self,sql):
        if getattr(self,'resources',None) is not None:
            output=bytearray()
            for raw in self.sql_blocks(sql,self.resources):
                require(len(output)+len(raw)<=LIMIT,'CLONE_METADATA_OUTPUT_CAP')
                output.extend(raw)
            return bytes(output)
        return capture(self.args('mysql.exe')+['--batch','--raw','--skip-column-names','--skip-reconnect'],data=sql.encode())

    def dump(self,databases):
        # Retained fail-closed entry for older tooling; never assemble a real DB
        # dump in RAM again. Pure fixture helpers may still take small bytes.
        require(tuple(databases) in (tuple(TARGETS),tuple(TARGETS.values())),'CLONE_DUMP_TARGET_SCOPE')
        raise RuntimeError('CLONE_STREAM_REQUIRED')

    def dump_args(self,databases):
        require(tuple(databases) in (tuple(TARGETS),tuple(TARGETS.values())),'CLONE_DUMP_TARGET_SCOPE')
        return self.args('mysqldump.exe')+['--single-transaction','--quick','--skip-lock-tables','--no-tablespaces','--set-gtid-purged=OFF',
            '--column-statistics=0','--hex-blob','--skip-add-drop-table','--skip-add-locks','--skip-disable-keys',
            '--skip-comments','--skip-extended-insert','--complete-insert','--order-by-primary','--skip-triggers',
            '--databases',*databases]

    def stream_env(self):
        keep={k:v for k,v in os.environ.items() if k.upper() in {'SYSTEMROOT','WINDIR','COMSPEC','PATHEXT','TEMP','TMP'}}
        keep['MYSQL_TEST_LOGIN_FILE']=str(LOGIN)
        return keep

    def dump_blocks(self,databases,resources):
        from .vendor_stream import native_stream
        with native_stream(self.dump_args(databases),env=self.stream_env(),resources=resources) as worker:
            yield from worker.blocks()

    def sql_blocks(self,sql,resources):
        from .vendor_stream import native_stream
        with native_stream(self.args('mysql.exe')+['--batch','--raw','--skip-column-names','--skip-reconnect'],
                           env=self.stream_env(),resources=resources,input_blocks=[sql.encode()]) as worker:
            yield from worker.blocks()

    def restore(self,verified):
        require(type(verified) is VerifiedRestore,'CLONE_VERIFIED_RESTORE_REQUIRED')
        from .vendor_stream import native_stream
        with native_stream(self.args('mysql.exe')+['--batch','--raw','--skip-column-names','--skip-reconnect'],
                           env=self.stream_env(),resources=verified.resources,input_blocks=verified.blocks()) as worker:
            for _ in worker.blocks():pass

    def preflight(self):
        from src.local_mysql import certificate_sha256,CA_SHA256
        require(certificate_sha256(CA)==CA_SHA256,'CLONE_LOCAL_CA_CHANGED')
        require(self.sql("SELECT CONCAT(VERSION(),'|',@@server_uuid);\n").strip()==
                b'8.0.46|c274c987-6628-11f1-986f-005056c00001','CLONE_SERVER_CHANGED')
        require(self.sql("SHOW SESSION STATUS LIKE 'Ssl_cipher';\n").strip().split(b'\t')[-1], 'CLONE_TLS_REQUIRED')
        require(int(self.sql("SELECT FIND_IN_SET('STRICT_TRANS_TABLES',@@SESSION.sql_mode);\n").strip())>0,
                'CLONE_STRICT_SQL_MODE_REQUIRED')
        require(self.sql('SELECT LEFT(@@datadir,2),@@global.log_bin,@@global.binlog_format;\n').strip()==b'C:\t1\tROW',
                'CLONE_STORAGE_OR_BINLOG_BASELINE_CHANGED')
        names="'thesis_web','thesis_ai'"
        queries=[f"SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA IN ({names}) AND (TABLE_TYPE<>'BASE TABLE' OR ENGINE<>'InnoDB');",
                 f"SELECT COUNT(*) FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA IN ({names});",
                 f"SELECT COUNT(*) FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA IN ({names});",
                 f"SELECT COUNT(*) FROM information_schema.EVENTS WHERE EVENT_SCHEMA IN ({names});",
                 f"SELECT COUNT(*) FROM information_schema.TABLES t WHERE TABLE_SCHEMA IN ({names}) AND NOT EXISTS (SELECT 1 FROM information_schema.TABLE_CONSTRAINTS c WHERE c.TABLE_SCHEMA=t.TABLE_SCHEMA AND c.TABLE_NAME=t.TABLE_NAME AND c.CONSTRAINT_TYPE='PRIMARY KEY');",
                 "SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME IN ('thesis_web_aiu07_rehearsal','thesis_ai_aiu07_rehearsal');"]
        require(self.sql('\n'.join(queries)+'\n').strip().splitlines()==[b'0']*len(queries),
                'CLONE_TARGET_EXISTS_OR_SOURCE_UNSUPPORTED')
        require(self.sql("SELECT COUNT(*) FROM thesis_web.chat_turns WHERE status='PROCESSING';\n").strip()==b'0',
                'CLONE_CHAT_NOT_DRAINED')
        require(self.sql("SELECT COUNT(*) FROM thesis_web.catalog_sync_jobs WHERE state<>'DONE';\n").strip()==b'0',
                'CLONE_QUEUE_NOT_DRAINED')


def data_fingerprints(raw,schemas):
    """Vendor --complete-insert bytes give a row-preserving comparison pre-DDL."""
    schema=None;table=None;digests={};counts={}
    for line in raw.decode('utf-8-sig').splitlines():
        use=re.fullmatch(r'USE `([A-Za-z0-9_]+)`;',line)
        if use:
            require(use[1] in schemas,'CLONE_FINGERPRINT_SCHEMA');schema=schemas[use[1]]
        create=re.fullmatch(r'CREATE TABLE `([A-Za-z0-9_]+)` \(',line)
        if create:
            table=(schema,create[1]);digests[table]=hashlib.sha256();counts[table]=0
        insert=re.match(r'INSERT INTO `([A-Za-z0-9_]+)`',line)
        if insert:
            table=(schema,insert[1]);require(table in digests,'CLONE_FINGERPRINT_TABLE')
            digests[table].update(line.encode()+b'\n');counts[table]+=1
    require(set(s for s,t in digests)==set(TARGETS),'CLONE_FINGERPRINT_INCOMPLETE')
    return {s+'.'+t:dict(rows=counts[(s,t)],sha256=d.hexdigest()) for (s,t),d in digests.items()}


def inspect_dump(blocks,schemas):
    """Full syntax validation and row/schema digests without retaining rows."""
    schema=None;digests={};counts={};whole=hashlib.sha256();ddl=hashlib.sha256();total=0
    def observed_blocks():
        nonlocal total
        for block in blocks:
            total+=len(block)
            require(total<=stream_backup.MAX_BACKUP_BYTES,'COPY_LOGICAL_INPUT_CAP')
            whole.update(block);yield block
    def observed_lines():
        nonlocal schema
        for raw in stream_backup.lines(observed_blocks()):
            line=raw.decode('utf-8-sig').rstrip('\r\n')
            use=re.fullmatch(r'USE `([A-Za-z0-9_]+)`;',line)
            if use:
                require(use[1] in schemas,'CLONE_FINGERPRINT_SCHEMA');schema=schemas[use[1]]
            create=re.fullmatch(r'CREATE TABLE `([A-Za-z0-9_]+)` \(',line)
            if create:
                key=(schema,create[1]);digests[key]=hashlib.sha256();counts[key]=0
            insert=re.match(r'INSERT INTO `([A-Za-z0-9_]+)`',line)
            if insert:
                key=(schema,insert[1]);require(key in digests,'CLONE_FINGERPRINT_TABLE')
                digests[key].update(line.encode()+b'\n');counts[key]+=1
            else:ddl.update((line+'\n').encode())
            yield raw
    # The rewriter's closed schema mapping also validates restore-format input.
    # Only validation of original dumps uses it; restored dumps use identity
    # fingerprinting below because they already contain the cloned DB names.
    if set(schemas)==set(TARGETS):
        for _ in rewrite_lines(observed_lines()):pass
    else:
        for _ in observed_lines():pass
    require(set(s for s,t in digests)==set(TARGETS),'CLONE_FINGERPRINT_INCOMPLETE')
    return dict(source_dump_sha256=whole.hexdigest(),dump_bytes=total,schema_sha256=ddl.hexdigest(),
                source_data={s+'.'+t:dict(rows=counts[(s,t)],sha256=d.hexdigest()) for (s,t),d in digests.items()})


class VerifiedRestore:
    """A sealed, fully read-back archive bound to this approved copy owner."""
    def __init__(self,packet,resources,digest):
        from .copy_resources import CopyResources,profile
        require(type(resources) is CopyResources,'CLONE_CONCRETE_RESOURCES_REQUIRED')
        self.path=Path(packet).resolve();self.root=self.path.parent;self.resources=resources
        self.manifest=auth.read(self.path);self.manifest_sha=auth.sha(self.path)
        require(self.path==(ROOT/self.manifest['run_id']/'manifest.json').resolve() and
                self.manifest['resource_profile']==profile(),'CLONE_PACKET_ROOT')
        self.approval_sha=auth.sha(self.root/'approval.json');self.activation_sha=auth.sha(self.root/'activation.json')
        self.digest=digest;self.archive=self.root/'backup-stream';self.guard()
        verified=inspect_dump(stream_backup.read_archive(self.archive,digest,guard=resources.guard),{s:s for s in TARGETS})
        require(all(verified[k]==self.manifest[k] for k in verified),'CLONE_SOURCE_SNAPSHOT_CHANGED')

    def guard(self):
        from datetime import datetime,timezone
        from .authorization import runtime_sources
        self.resources.guard()
        require(auth.sha(self.path)==self.manifest_sha and auth.sha(self.root/'approval.json')==self.approval_sha and
                auth.sha(self.root/'activation.json')==self.activation_sha,'CLONE_AUTHORITY_CHANGED')
        a=auth.read(self.root/'approval.json');active=auth.read(self.root/'activation.json')
        require(a.get('approved') is True and a.get('scope')=='AIU07_ENCRYPTED_BACKUP_EXCLUSIVE_COPY' and
                a.get('manifest_sha256')==active['manifest_sha256']==self.manifest_sha and
                active['pid']==os.getpid() and active['created_us']==auth.process_time(os.getpid()) and
                active['started_monotonic']==self.resources.started and
                datetime.now(timezone.utc)<datetime.fromisoformat(active['expires_at']), 'CLONE_ACTIVE_AUTHORITY_REQUIRED')
        require(self.manifest['source_pins']=={p.relative_to(auth.PRODUCT).as_posix():auth.sha(p) for p in runtime_sources()},
                'CLONE_SOURCE_CHANGED')

    def blocks(self):
        self.guard()
        with (self.root/'restore-start.json').open('x',encoding='utf-8') as f:
            json.dump(dict(manifest_sha256=self.manifest_sha,archive_manifest_sha256=self.digest,pid=os.getpid()),f)
            f.flush();os.fsync(f.fileno())
        # Explicit accepted choice A: this connection only. The dump parser
        # still rejects injected SQL_LOG_BIN or GLOBAL statements in its input.
        yield b'SET SESSION sql_log_bin=0;\n'
        yield from stream_backup.batches(rewrite_lines(stream_backup.lines(
            stream_backup.read_archive(self.archive,self.digest,guard=self.resources.guard))))


def backup_copy(packet):
    """Only invoked after the operator has reviewed a fresh exact copy packet."""
    from .authorization import runtime_sources
    from .native import require_quiet
    path=Path(packet).resolve();m=auth.read(path)
    require(re.fullmatch('[a-z0-9-]{1,32}',m.get('run_id','')) and
            path==(ROOT/m['run_id']/'manifest.json').resolve(), 'CLONE_PACKET_ROOT')
    fields={'schema','run_id','source_pins','source_dump_sha256','source_data','dump_bytes','schema_sha256','resource_profile'}
    from .copy_resources import CopyResources,WINDOW_SECONDS,profile
    require(set(m)==fields and m['schema']=='aiu07-exclusive-backup-copy-v2-stream' and
            m['resource_profile']==profile(),'CLONE_PACKET_SCOPE')
    require(m['source_pins']=={p.relative_to(auth.PRODUCT).as_posix():auth.sha(p) for p in runtime_sources()},
            'CLONE_SOURCE_CHANGED')
    a=auth.read(path.with_name('approval.json'))
    require(a.get('approved') is True and a.get('scope')=='AIU07_ENCRYPTED_BACKUP_EXCLUSIVE_COPY'
            and a.get('manifest_sha256')==auth.sha(path),'CLONE_EXACT_APPROVAL_REQUIRED')
    rows_path=path.with_name('rows-manifest.json')
    rows=auth.read(rows_path)
    require(a.get('rows_manifest_sha256')==auth.sha(rows_path) and rows['copy_manifest_sha256']==auth.sha(path),
            'CLONE_EXACT_ROW_REVIEW_REQUIRED')
    require(rows.get('schema')=='aiu07-full-sha256-row-review-v1' and set(rows['source_rows'])==set(m['source_data']) and
            all(rows['source_rows'][k]['rows']==m['source_data'][k]['rows'] for k in m['source_data']),
            'CLONE_FULL_ROW_COVERAGE_REQUIRED')
    require_quiet()
    root=path.parent
    resources=CopyResources(stop_file=root/'stop.request')
    with (root/'activation.json').open('x',encoding='utf-8') as f:
        from datetime import datetime,timedelta,timezone
        now=datetime.now(timezone.utc)
        approved=datetime.fromisoformat(a['approved_at_utc'])
        require(approved.tzinfo is not None and timedelta(0)<=now-approved<=timedelta(minutes=10),'CLONE_APPROVAL_STALE')
        json.dump(dict(pid=os.getpid(),created_us=auth.process_time(os.getpid()),manifest_sha256=auth.sha(path),
                       started_monotonic=resources.started,started_at=now.isoformat(),
                       expires_at=(now+timedelta(seconds=WINDOW_SECONDS)).isoformat()),f)
        f.flush();os.fsync(f.fileno())
    cli=MysqlCli();cli.resources=resources
    try:
        cli.preflight();resources.guard()
        require(Path(root).drive.upper()=='D:','CLONE_ENCRYPTED_BACKUP_DRIVE_REQUIRED')
        import shutil
        require(shutil.disk_usage(root).free>m['dump_bytes']+512*1024**2,'CLONE_BACKUP_DISK_HEADROOM')
        backup=root/'backup-stream'
        digest=stream_backup.archive(cli.dump_blocks(tuple(TARGETS),resources),backup,guard=resources.guard)
        # Exhaust and verify EVERY encrypted part, original row fingerprint and
        # SQL statement before any process is opened for restoring the clone.
        verified=VerifiedRestore(path,resources,digest)
        require(m['source_pins']=={p.relative_to(auth.PRODUCT).as_posix():auth.sha(p) for p in runtime_sources()},
                'CLONE_SOURCE_CHANGED')
        cli.preflight();resources.guard()
        cli.restore(verified)
        from .full_fingerprint import fingerprint,source_ddl
        copied=fingerprint(cli,tuple(TARGETS.values()),resources)
        require(copied==rows['source_rows'],'CLONE_COPY_DATA_MISMATCH')
        original=fingerprint(cli,tuple(TARGETS),resources)
        require(original==rows['source_rows'] and source_ddl(cli)==rows['source_ddl'],'CLONE_ORIGINAL_DATA_CHANGED')
        receipt=dict(status='COPY_DATA_PASS_ONLY',source_dump_sha256=m['source_dump_sha256'],
                     encrypted_backup_manifest_sha256=digest,tables=len(m['source_data']),resources=resources.snapshot(),
                     limits='No migration/model/publication/runtime. Partial targets retained; no drop/reset/retry.')
        with (root/'result.json').open('x',encoding='utf-8') as f:json.dump(receipt,f)
        return receipt
    except BaseException as exc:
        import traceback
        failure=dict(status='FAILED_INSPECT_NO_RETRY',type=type(exc).__name__,resources=resources.snapshot(),
                     frames=[f'{f.filename}:{f.lineno}:{f.name}' for f in traceback.extract_tb(exc.__traceback__)])
        if re.fullmatch('[A-Z0-9_]{1,80}',str(exc)):failure['code']=str(exc)
        if hasattr(exc,'details'):failure['vendor']=exc.details
        with (root/'failure.json').open('x',encoding='utf-8') as f:json.dump(failure,f)
        raise RuntimeError('CLONE_FAILED_INSPECT_RETAINED_RECEIPT_NO_RETRY') from None
