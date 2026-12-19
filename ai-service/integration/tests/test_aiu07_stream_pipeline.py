"""Native stdlib pipes and logical SQL streams; no real SQL/model/provider calls."""
import hashlib
import json
import os
from pathlib import Path
import sys
import time
import tracemalloc
import unittest

from aiu07.clone import inspect_dump,TARGETS,MysqlCli
from aiu07.clone_sql import rewrite_dump,rewrite_lines
from aiu07.stream_backup import batches,lines
from aiu07.vendor_stream import native_stream,VendorFailure
from test_aiu07_clone_sql import fixture


class FixtureResources:
    def __init__(self,seconds=15):self.deadline=time.monotonic()+seconds
    def guard(self,process=None):
        if time.monotonic()>=self.deadline:raise RuntimeError('COPY_WINDOW_EXPIRED')


class StreamPipelineTests(unittest.TestCase):
    def vendor(self,mode):
        entry=Path(__file__).parent/'fixtures/copy_vendor.py'
        return [sys._base_executable,'-I','-S','-B',str(entry),mode]
    def env(self):return {k:v for k,v in os.environ.items() if k.upper() in ('SYSTEMROOT','WINDIR','TEMP','TMP')}

    def test_native_output_and_echo_are_fully_drained_and_owned_process_exits(self):
        resources=FixtureResources()
        with native_stream(self.vendor('output'),env=self.env(),resources=resources) as child:
            total=sum(len(x) for x in child.blocks())
        self.assertEqual(total,len(b'fixture-output-'*4096)*64)
        self.assertIsNotNone(child.process.poll())
        data=b'fixture-input\n'*20000
        with native_stream(self.vendor('echo'),env=self.env(),resources=resources,
                           input_blocks=(data[i:i+65536] for i in range(0,len(data),65536))) as child:
            h=hashlib.sha256()
            for block in child.blocks():h.update(block)
        self.assertEqual(h.hexdigest(),hashlib.sha256(data).hexdigest())
        self.assertFalse(any(t.is_alive() for t in child.threads))

    def test_failure_retains_only_sanitized_vendor_diagnostics(self):
        with self.assertRaises(VendorFailure) as e:
            with native_stream(self.vendor('failure'),env=self.env(),resources=FixtureResources()) as child:
                for _ in child.blocks():pass
        details=e.exception.details
        self.assertEqual((details['exit_code'],details['mysql_error_number']),(7,1234))
        self.assertNotIn('FIXTURE_PRIVATE_TEXT',json.dumps(details))
        self.assertIsNotNone(child.process.poll())

    def test_deadline_cancels_only_the_owned_silent_process_and_reaps_threads(self):
        with self.assertRaises((RuntimeError,VendorFailure)):
            with native_stream(self.vendor('hang'),env=self.env(),resources=FixtureResources(.4)) as child:
                for _ in child.blocks():pass
        self.assertIsNotNone(child.process.poll())
        self.assertFalse(any(t.is_alive() for t in child.threads))

    def test_full_schema_validation_before_restore_preserves_data_literals(self):
        raw=fixture()
        inspected=inspect_dump((raw[i:i+23] for i in range(0,len(raw),23)),{s:s for s in TARGETS})
        self.assertEqual(inspected['source_dump_sha256'],hashlib.sha256(raw).hexdigest())
        self.assertEqual(inspected['dump_bytes'],len(raw))
        rewritten=b''.join(batches(rewrite_lines(lines([raw]))))
        self.assertEqual(rewritten,rewrite_dump(raw))
        copied=inspect_dump([rewritten],{v:k for k,v in TARGETS.items()})
        self.assertEqual(inspected['source_data'],copied['source_data'])
        with self.assertRaisesRegex((RuntimeError,ValueError),'STATEMENT_UNSUPPORTED'):
            inspect_dump([raw+b'DROP DATABASE `thesis_web`;\n'],{s:s for s in TARGETS})

    def test_logical_large_stream_does_not_accumulate_data_rows(self):
        prefix=fixture();marker=b'INSERT INTO `control` VALUES (1);'
        header,tail=prefix.split(marker)
        row=b"INSERT INTO `control` VALUES ('"+b'x'*1024+b"');\n"
        def blocks():
            yield header
            for _ in range(50000):yield row
            yield tail
        tracemalloc.start()
        try:
            result=inspect_dump(blocks(),{s:s for s in TARGETS})
            _,peak=tracemalloc.get_traced_memory()
        finally:tracemalloc.stop()
        self.assertGreater(result['dump_bytes'],50*1024**2-1024**2)
        self.assertEqual(result['source_data']['thesis_ai.control']['rows'],50000)
        self.assertLess(peak,8*1024**2)

    def test_unverified_restore_and_buffered_dump_are_refused_without_native_start(self):
        cli=MysqlCli()
        with self.assertRaisesRegex(RuntimeError,'VERIFIED_RESTORE_REQUIRED'):cli.restore(iter([b'unsafe']))
        with self.assertRaisesRegex(RuntimeError,'STREAM_REQUIRED'):cli.dump(tuple(TARGETS))
