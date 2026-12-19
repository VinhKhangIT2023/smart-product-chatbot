"""Meaningful copy/preservation/drain fixtures; no real SQL, grants or backups."""
from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile
from types import SimpleNamespace
import unittest

from aiu07.clone import data_fingerprints,MysqlCli
from aiu07.clone_sql import rewrite_dump,TARGETS
from aiu07.lifecycle import observe_drain
from aiu07.preservation import quote,snapshot,verify_old_rows
from test_aiu07_clone_sql import fixture


class CopyLifecycleTests(unittest.TestCase):
    def test_cloned_dump_retains_exact_rows_including_database_names_inside_values(self):
        original=data_fingerprints(fixture(),{s:s for s in TARGETS})
        copied=data_fingerprints(rewrite_dump(fixture()),{v:k for k,v in TARGETS.items()})
        self.assertEqual(original,copied)
        changed=fixture().replace(b'are literal data',b'data changed')
        self.assertNotEqual(original,data_fingerprints(changed,{s:s for s in TARGETS}))

    def test_vendor_configuration_is_pinned_and_dumps_cannot_target_other_schemas(self):
        cli=MysqlCli()
        argv=cli.args('mysqldump.exe')
        self.assertEqual(argv[1],'--no-defaults')
        self.assertIn('--ssl-mode=VERIFY_CA',argv)
        self.assertNotIn('--connect-timeout=5',argv)
        self.assertIn('--connect-timeout=5',cli.args('mysql.exe'))
        self.assertFalse(any('password' in x.lower() for x in argv))
        with self.assertRaisesRegex(RuntimeError,'TARGET_SCOPE'):cli.dump(('thesis_web_test',))

    def test_common_column_snapshot_orders_and_limits_to_old_pk_without_unsafe_literals(self):
        seen=[]
        cli=SimpleNamespace(sql=lambda sql:seen.append(sql) or b'["31",null]\n')
        specs={'orders':dict(columns=['id','note'],primary=['id'],maximum=[18])}
        value=snapshot(cli,specs)
        self.assertEqual(value['orders']['rows'],1)
        self.assertIn('CONVERT(0x3138 USING utf8mb4)',seen[0])
        self.assertIn('HEX(CAST(`note` AS BINARY))',seen[0])
        self.assertIn('START TRANSACTION READ ONLY',seen[0])
        self.assertEqual(verify_old_rows(cli,dict(specs=specs,rows=value))['status'],'OLD_BUSINESS_ROWS_PASS')
        with self.assertRaisesRegex(RuntimeError,'OLD_ROWS_CHANGED'):
            verify_old_rows(SimpleNamespace(sql=lambda sql:b'[]\n'),dict(specs=specs,rows=value))
        with self.assertRaises(RuntimeError):quote('orders; DROP TABLE orders')

    def test_drain_waits_for_context_and_reservations_without_mutating_unknown(self):
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp);context=root/'fixture.sqlite'
            with closing(sqlite3.connect(context)) as db:
                db.execute('CREATE TABLE turns(state TEXT)');db.execute("INSERT INTO turns VALUES('CLAIMED')");db.commit()
            summary=dict(branch_reserved_usd='0',unresolved_reserved_usd='0')
            budget=SimpleNamespace(summary=lambda:summary)
            (root/'drain.request').touch()
            observe_drain(root,context,budget,'a'*64,123)
            self.assertFalse((root/'drained.json').exists())
            with closing(sqlite3.connect(context)) as db:db.execute("UPDATE turns SET state='UNKNOWN'");db.commit()
            summary['branch_reserved_usd']='0.014';observe_drain(root,context,budget,'a'*64,123)
            self.assertFalse((root/'drained.json').exists())
            summary['branch_reserved_usd']='0';observe_drain(root,context,budget,'a'*64,123)
            self.assertEqual(json.loads((root/'drained.json').read_bytes())['pid'],123)
            with closing(sqlite3.connect(context)) as db:self.assertEqual(db.execute('SELECT state FROM turns').fetchone()[0],'UNKNOWN')
