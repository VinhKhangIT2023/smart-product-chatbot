"""Full readback proof shape and invalid-digest fences, using SQL fixtures."""
import hashlib
import json
from types import SimpleNamespace
import unittest
from aiu07.full_fingerprint import fingerprint
from aiu07.clone_sql import TARGETS


class FingerprintTests(unittest.TestCase):
    def test_same_typed_values_match_across_closed_schema_aliases(self):
        seen=[]
        columns=[['records','id','bigint','NO',None,'',None,'PRI'],
                 ['records','payload','longblob','YES',None,'',None,'']]
        raw=(b'a'*64+b'\n'+b'b'*64+b'\n')
        cli=SimpleNamespace(sql=lambda sql:('\n'.join(json.dumps(r) for r in columns)+'\n').encode(),
                            sql_blocks=lambda sql,r:seen.append(sql) or iter([raw[:39],raw[39:]]))
        resource=SimpleNamespace(guard=lambda *a:None)
        original=fingerprint(cli,tuple(TARGETS),resource)
        copied=fingerprint(cli,tuple(TARGETS.values()),resource)
        self.assertEqual(original,copied)
        self.assertEqual(original['thesis_web.records']['rows'],2)
        self.assertEqual(original['thesis_web.records']['sha256'],hashlib.sha256(raw).hexdigest())
        self.assertTrue(all('SET TRANSACTION READ ONLY' in sql and 'SHA2(CAST(JSON_ARRAY(' in sql for sql in seen))
        self.assertTrue(all('HEX(CAST(`payload` AS BINARY))' in sql for sql in seen))
        self.assertIn('`thesis_web_aiu07_rehearsal`.`records`',seen[2])

    def test_null_invalid_digest_or_outside_database_is_never_accepted(self):
        meta=json.dumps(['records','id','bigint','NO',None,'',None,'PRI']).encode()+b'\n'
        resource=SimpleNamespace(guard=lambda *a:None)
        for raw in (b'NULL\n',b'not-a-hash\n',b'a'*65+b'\n'):
            cli=SimpleNamespace(sql=lambda sql:meta,sql_blocks=lambda sql,r:iter([raw]))
            with self.assertRaisesRegex(RuntimeError,'SERVER_ROW_DIGEST_INVALID'):
                fingerprint(cli,tuple(TARGETS),resource)
        with self.assertRaisesRegex(RuntimeError,'DATABASE_SCOPE'):
            fingerprint(None,('thesis_web_test',),resource)
