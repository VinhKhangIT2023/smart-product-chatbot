"""Tiny encrypted-stream fixtures; no customer data, DB or real backup."""
import hashlib
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from aiu07 import stream_backup as stream


class StreamBackupTests(unittest.TestCase):
    def test_chunk_boundaries_whole_hash_and_tampering(self):
        with tempfile.TemporaryDirectory() as temp,patch.object(stream,'CHUNK_BYTES',16):
            root=Path(temp)/'fixture'
            protect=lambda b:b'FIXTURE:'+b[::-1]
            unprotect=lambda b:b[8:][::-1]
            raw=b'fixture line one\nfixture line two\n'
            digest=stream.archive([raw[i:i+7] for i in range(0,len(raw),7)],root,protect=protect)
            self.assertEqual(b''.join(stream.read_archive(root,digest,unprotect=unprotect)),raw)
            self.assertEqual(list(stream.lines([raw[:4],raw[4:19],raw[19:]])),raw.splitlines(keepends=True))
            (root/'part-000000.dpapi').write_bytes(b'changed')
            with self.assertRaisesRegex(RuntimeError,'STORED_PART_CHANGED'):
                list(stream.read_archive(root,digest,unprotect=unprotect))

    def test_disk_and_line_caps_fail_closed_and_keep_partial_evidence(self):
        with tempfile.TemporaryDirectory() as temp,patch.object(stream,'CHUNK_BYTES',8),patch.object(stream,'MAX_BACKUP_BYTES',10):
            root=Path(temp)/'fixture'
            with self.assertRaisesRegex(RuntimeError,'DISK_CAP'):
                stream.archive([b'12345678',b'abcdefgh'],root,protect=lambda b:b)
            self.assertTrue((root/'part-000000.dpapi').exists())
            self.assertFalse((root/'manifest.json').exists())
            with self.assertRaises(FileExistsError):stream.archive([b'x'],root,protect=lambda b:b)
        with self.assertRaisesRegex(RuntimeError,'SQL_LINE_BOUND'):
            list(stream.lines([b'12345',b'6789'],maximum=8))
