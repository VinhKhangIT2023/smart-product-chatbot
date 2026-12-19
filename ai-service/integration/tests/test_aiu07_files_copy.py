"""Exclusive physical copy fixtures; no real catalog, media, DB or models."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch,PropertyMock
from uuid import uuid4
from aiu06 import authorization as auth
from aiu06.serial_product import files
from aiu07 import files_copy as fc
from aiu07 import clone
from aiu07.deployment import Deployment


class PhysicalCopyTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();self.addCleanup(self.tmp.cleanup);root=Path(self.tmp.name)
        self.ai=root/'ai';self.media=root/'media';self.copy=root/'copies';self.folder=self.copy/'fixture'
        self.folder.mkdir(parents=True);(self.media/'objects').mkdir(parents=True)
        self.version=str(uuid4());self.attempt=str(uuid4());self.key=str(uuid4())+'.png'
        self.source=self.ai/'System_ChatBox/runtime-artifacts/generations'/self.version/self.attempt
        self.source.mkdir(parents=True);(self.source/'proof.json').write_bytes(b'FIXTURE_ONLY_NOT_A_MODEL_PROOF')
        self.obj=self.media/'objects'/self.key;self.obj.write_bytes(b'FIXTURE_BYTES_NOT_REAL_IMAGE')
        self.dest=root/'rehearsal-artifacts';self.packet=self.folder/'files-manifest.json'
        self.m=dict(schema='aiu07-pinned-files-copy-v1',version=self.version,attempt=self.attempt,
                    artifact_files=files(self.source),media=[dict(key=self.key,size=self.obj.stat().st_size,sha256=auth.sha(self.obj))])
        self.packet.write_text(json.dumps(self.m))
        (self.folder/'files-approval.json').write_text(json.dumps(dict(approved=True,scope='AIU07_REHEARSAL_ARTIFACTS_MEDIA_COPY',manifest_sha256=auth.sha(self.packet))))
        for p in (patch.object(auth,'AI',self.ai),patch.object(clone,'ROOT',self.copy),patch.object(fc,'MEDIA',self.media),
                  patch.object(fc,'DESTINATION',self.media/'tmp/rehearsal'),patch.object(Deployment,'artifact_root',new_callable=PropertyMock,return_value=self.dest),
                  patch('aiu07.native.require_quiet')):
            p.start();self.addCleanup(p.stop)

    def test_physical_copy_keeps_original_bytes_and_refuses_overwrite(self):
        before=files(self.source);result=fc.copy_files(self.packet)
        self.assertEqual(result['status'],'PHYSICAL_COPY_PASS_NOT_MODEL_PROOF')
        self.assertEqual(files(self.source),before)
        self.assertEqual(files(self.dest/self.version/self.attempt),before)
        self.assertEqual((fc.DESTINATION/'objects'/self.key).read_bytes(),self.obj.read_bytes())
        with self.assertRaisesRegex(RuntimeError,'TARGET_EXISTS_NO_OVERWRITE'):fc.copy_files(self.packet)

    def test_tampered_source_or_wrong_approval_does_not_copy(self):
        self.obj.write_bytes(b'changed fixture bytes')
        with self.assertRaisesRegex(RuntimeError,'SOURCE_CHANGED'):fc.copy_files(self.packet)
        self.assertFalse(self.dest.exists());self.assertFalse((self.folder/'files-activation.json').exists())
        (self.folder/'files-approval.json').write_text('{}')
        with self.assertRaisesRegex(RuntimeError,'EXACT_APPROVAL'):fc.copy_files(self.packet)
