"""Approved-copy fixtures with fake SQL; encrypted fixture bytes only."""
from datetime import datetime,timezone
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from aiu06 import authorization as auth
from aiu07 import clone,copy_resources,stream_backup
from aiu07.clone_sql import rewrite_dump,TARGETS
from test_aiu07_clone_sql import fixture


class CopyAuthorityTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.base=Path(self.temp.name);self.root=self.base/'fixture';self.root.mkdir()
        self.path=self.root/'manifest.json';self.raw=fixture();self.restore_calls=0;self.sql=None
        observed=clone.inspect_dump([self.raw],{s:s for s in TARGETS})
        m=dict(schema='aiu07-exclusive-backup-copy-v2-stream',run_id='fixture',resource_profile=copy_resources.profile(),
               source_pins={},**observed)
        self.path.write_text(json.dumps(m))
        self.rows={k:dict(rows=v['rows'],sha256='a'*64,columns=[]) for k,v in observed['source_data'].items()}
        (self.root/'rows-manifest.json').write_text(json.dumps(dict(schema='aiu07-full-sha256-row-review-v1',
             copy_manifest_sha256=auth.sha(self.path),source_rows=self.rows,source_ddl={'fixture':'DDL_SHA256'})))
        (self.root/'approval.json').write_text(json.dumps(dict(approved=True,scope='AIU07_ENCRYPTED_BACKUP_EXCLUSIVE_COPY',
             manifest_sha256=auth.sha(self.path),rows_manifest_sha256=auth.sha(self.root/'rows-manifest.json'),
             approved_at_utc=datetime.now(timezone.utc).isoformat())))
        test=self
        class SqlFixture:
            def preflight(inner):pass
            def dump_blocks(inner,databases,resources):
                yield test.raw if tuple(databases)==tuple(TARGETS) else rewrite_dump(test.raw)
            def restore(inner,verified):
                test.restore_calls+=1
                test.sql=b''.join(verified.blocks())
        for p in (patch.object(clone,'ROOT',self.base),patch.object(clone,'MysqlCli',SqlFixture),
                  patch('aiu07.authorization.runtime_sources',return_value=set()),patch('aiu07.native.require_quiet'),
                  patch('aiu07.full_fingerprint.fingerprint',return_value=self.rows),
                  patch('aiu07.full_fingerprint.source_ddl',return_value={'fixture':'DDL_SHA256'}),
                  patch.object(copy_resources,'memory',return_value=dict(peak_commit_bytes=20*1024**2,commit_bytes=20*1024**2,rss_bytes=20*1024**2)),
                  patch.object(copy_resources,'available',return_value=8*1024**3),
                  patch('shutil.disk_usage',return_value=type('Disk',(),{'free':100*1024**3})())):
            p.start();self.addCleanup(p.stop)

    def test_full_archive_verified_then_only_clone_sql_and_session_binlog_switch(self):
        if self.root.drive.upper()!='D:':self.skipTest('Fixture TEMP must be on workspace D drive')
        result=clone.backup_copy(self.path)
        self.assertEqual(result['status'],'COPY_DATA_PASS_ONLY');self.assertEqual(self.restore_calls,1)
        self.assertTrue(self.sql.startswith(b'SET SESSION sql_log_bin=0;\n'))
        self.assertNotIn(b'SET GLOBAL',self.sql)
        self.assertNotIn(b'FOREIGN_KEY_CHECKS=0',self.sql)
        for line in self.sql.splitlines():
            if line.startswith(b'USE '):self.assertIn(line,(b'USE `thesis_web_aiu07_rehearsal`;',b'USE `thesis_ai_aiu07_rehearsal`;'))
        self.assertTrue((self.root/'restore-start.json').exists())
        with self.assertRaises(FileExistsError):clone.backup_copy(self.path)
        self.assertEqual(self.restore_calls,1)

    def test_corrupted_archive_never_opens_sql_restore_and_retains_failure(self):
        if self.root.drive.upper()!='D:':self.skipTest('Fixture TEMP must be on workspace D drive')
        original=stream_backup.archive
        def corrupt(*args,**kwargs):
            digest=original(*args,**kwargs)
            (Path(args[1])/'part-000000.dpapi').write_bytes(b'corrupted fixture')
            return digest
        with patch.object(stream_backup,'archive',corrupt),self.assertRaisesRegex(RuntimeError,'CLONE_FAILED'):
            clone.backup_copy(self.path)
        self.assertEqual(self.restore_calls,0)
        self.assertEqual(json.loads((self.root/'failure.json').read_bytes())['code'],'STREAM_STORED_PART_CHANGED')
        self.assertTrue((self.root/'backup-stream').is_dir())
        self.assertFalse((self.root/'restore-start.json').exists())

    def test_other_scope_or_resource_policy_never_creates_activation(self):
        (self.root/'approval.json').write_text('{}')
        with self.assertRaisesRegex(RuntimeError,'EXACT_APPROVAL'):clone.backup_copy(self.path)
        self.assertFalse((self.root/'activation.json').exists())
        self.assertEqual(self.restore_calls,0)

    def test_row_readback_mismatch_never_emits_copy_pass(self):
        if self.root.drive.upper()!='D:':self.skipTest('Fixture TEMP must be on workspace D drive')
        with patch('aiu07.full_fingerprint.fingerprint',return_value={'fixture':'CHANGED'}):
            with self.assertRaisesRegex(RuntimeError,'CLONE_FAILED'):clone.backup_copy(self.path)
        self.assertEqual(self.restore_calls,1)
        self.assertFalse((self.root/'result.json').exists())
        self.assertEqual(json.loads((self.root/'failure.json').read_bytes())['code'],'CLONE_COPY_DATA_MISMATCH')


class CopyResourceTests(unittest.TestCase):
    def test_controller_vendor_host_disk_time_and_operator_stop_are_independent_fences(self):
        with tempfile.TemporaryDirectory() as temp:
            path=Path(temp)/'stop.request'
            state=dict(own=1,child=1,free=8*1024**3,c=100*1024**3,d=100*1024**3)
            def mem(handle=None):return dict(peak_commit_bytes=state['own'] if handle is None else state['child'])
            def disk(drive):return type('Disk',(),{'free':state['c' if drive=='C:/' else 'd']})()
            with patch.object(copy_resources,'memory',side_effect=mem),patch.object(copy_resources,'available',side_effect=lambda:state['free']),patch.object(copy_resources.shutil,'disk_usage',side_effect=disk):
                r=copy_resources.CopyResources(stop_file=path)
                child=type('Child',(),{'_handle':1,'poll':lambda self:None})()
                cases=[('own',copy_resources.PYTHON_COMMIT+1,'PYTHON_COMMIT_CAP'),
                       ('child',copy_resources.VENDOR_COMMIT+1,'VENDOR_COMMIT_CAP'),
                       ('free',copy_resources.HOST_FLOOR-1,'HOST_RAM_FLOOR'),
                       ('c',r.disk_c-copy_resources.CLONE_LIMIT-1,'DRIVE_GROWTH_CAP'),
                       ('d',r.disk_d-copy_resources.BACKUP_LIMIT-1,'DRIVE_GROWTH_CAP')]
                for key,value,code in cases:
                    old=state[key];state[key]=value
                    with self.assertRaisesRegex(RuntimeError,code):r.guard(child)
                    state[key]=old
                path.touch()
                with self.assertRaisesRegex(RuntimeError,'OPERATOR_STOP'):r.guard()
                path.unlink();r.deadline=0
                with self.assertRaisesRegex(RuntimeError,'WINDOW_EXPIRED'):r.guard()
