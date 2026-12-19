"""No HTTP/SQL/model tests for separately approved finite legacy rollback smoke."""
from datetime import datetime,timezone
import hashlib
import json
import os
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from uuid import uuid4
from aiu07 import legacy_rollback as rollback
from aiu06 import authorization as auth


class LegacyRollbackTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();self.addCleanup(self.tmp.cleanup)
        root=Path(self.tmp.name);self.folder=root/'fixture';self.folder.mkdir()
        self.path=self.folder/'manifest.json';self.message='fixture legacy smoke only'
        self.m=dict(schema='aiu07-legacy-rollback-smoke-v2',run_id='fixture',deployment='REHEARSAL',
                    source_pins={},legacy_pins={},catalog=dict(version=str(uuid4()),attempt=str(uuid4()),proof_sha256='a'*64),
                    message_sha256=hashlib.sha256(self.message.encode()).hexdigest(),
                    caps=rollback.CAPS,resources=rollback.RESOURCE_PROFILE)
        self.path.write_text(json.dumps(self.m))
        (self.folder/'approval.json').write_text(json.dumps(dict(approved=True,scope='AIU07_LEGACY_ROLLBACK_SMOKE',
             manifest_sha256=auth.sha(self.path),approved_at_utc=datetime.now(timezone.utc).isoformat())))
        for p in (patch.object(rollback,'ROOT',root),patch.object(rollback.LegacyAuthority,'verify_sources')):
            p.start();self.addCleanup(p.stop)

    def test_fixed_single_attempt_and_no_provider_before_selected_smoke(self):
        grant=rollback.LegacyAuthority(self.path)
        post=SimpleNamespace(method='POST',url='https://openrouter.ai/api/v1/chat/completions',
                             content=json.dumps(dict(model='qwen/qwen3.8-27b',max_tokens=600)).encode())
        with self.assertRaisesRegex(RuntimeError,'POST_SCOPE'):grant.http(post)
        value=dict(session_id=None,message=self.message,catalog_version=self.m['catalog']['version'])
        def execute(v):
            grant.http(post);grant.http(post)
            with self.assertRaisesRegex(RuntimeError,'POST_SCOPE'):grant.http(post)
            return 'fixture result'
        call=grant.wrap_execute(execute)
        self.assertEqual(call(value),'fixture result')
        with self.assertRaisesRegex(RuntimeError,'FIXED_SMOKE_SCOPE'):call(value)
        self.assertEqual(grant.posts,2)
        with self.assertRaises(FileExistsError):rollback.LegacyAuthority(self.path)

    def test_failed_attempt_or_expiry_never_refills_authority(self):
        grant=rollback.LegacyAuthority(self.path)
        def fail(v):raise ValueError('fixture fail before POST')
        value=dict(session_id=None,message=self.message,catalog_version=self.m['catalog']['version'])
        with self.assertRaises(ValueError):grant.wrap_execute(fail)(value)
        with self.assertRaisesRegex(RuntimeError,'FIXED_SMOKE_SCOPE'):grant.wrap_execute(lambda v:None)(value)
        grant.deadline=0
        with self.assertRaisesRegex(RuntimeError,'WINDOW_CLOSED'):grant.guard()

    def test_metadata_startup_is_only_two_and_never_falls_back_to_other_host(self):
        grant=rollback.LegacyAuthority(self.path)
        for endpoint in ('key','models/qwen/qwen3.8-27b/endpoints'):
            grant.http(SimpleNamespace(method='GET',url='https://openrouter.ai/api/v1/'+endpoint))
        with self.assertRaisesRegex(RuntimeError,'METADATA_CAP'):
            grant.http(SimpleNamespace(method='GET',url='https://openrouter.ai/api/v1/key'))
        with self.assertRaisesRegex(RuntimeError,'METADATA_CAP'):
            grant.http(SimpleNamespace(method='GET',url='https://unapproved.example/key'))

    def test_two_loads_are_ordered_and_exclusive(self):
        grant=rollback.LegacyAuthority(self.path)
        with self.assertRaises(FileNotFoundError):grant.claim_minilm('serve')
        grant.claim_minilm('verify')
        with self.assertRaises(FileExistsError):grant.claim_minilm('verify')
        witness=dict(manifest_sha256=grant.sha,reaped=True,exit_code=1)
        (self.folder/'verification.json').write_text(json.dumps(witness))
        with self.assertRaisesRegex(RuntimeError,'NOT_REAPED'):grant.claim_minilm('serve')
        witness.update(verification_complete=True,completion_sha256='b'*64);(self.folder/'verification.json').write_text(json.dumps(witness))
        grant.claim_minilm('serve')
        with self.assertRaises(FileExistsError):grant.claim_minilm('serve')

    def test_model_child_bound_to_parent_and_consumed_once(self):
        grant=rollback.LegacyAuthority(self.path);case=grant.claim_minilm('verify')
        # Full pins are checked by the production child. Limit the fixture's
        # source set to the same synthetic set used by its manifest.
        base=auth.AI/'System_ChatBox'
        self.m['legacy_pins']={p.relative_to(base).as_posix():auth.sha(p) for p in
            list((base/'src').rglob('*.py'))+list((base/'scripts').glob('*.py'))+[base/'main.py']}
        self.path.write_text(json.dumps(self.m));digest=auth.sha(self.path)
        for name in ('approval.json','activation.json','minilm-verify.json'):
            p=self.folder/name;value=json.loads(p.read_text());value['manifest_sha256']=digest;p.write_text(json.dumps(value))
        with patch('aiu07.authorization.runtime_sources',return_value=set()), patch.object(rollback.os,'getppid',return_value=os.getpid()):
            until,deployment=rollback.verify_model_case(case,self.m['catalog']['version'],self.m['catalog']['proof_sha256'])
            self.assertEqual(deployment.name,'REHEARSAL')
            self.assertGreater(until,datetime.now(timezone.utc))
            with self.assertRaises(FileExistsError):
                rollback.verify_model_case(case,self.m['catalog']['version'],self.m['catalog']['proof_sha256'])

    def test_no_reuse_old_one_load_profile(self):
        self.m['caps']=dict(rollback.CAPS,minilm_starts=1)
        self.path.write_text(json.dumps(self.m))
        with self.assertRaisesRegex(RuntimeError,'PACKET_SCOPE'):rollback.LegacyAuthority(self.path)

    def test_changed_target_without_new_approval_is_refused(self):
        self.m['deployment']='DEMO';self.path.write_text(json.dumps(self.m))
        with self.assertRaisesRegex(RuntimeError,'EXACT_APPROVAL'):rollback.LegacyAuthority(self.path)
        self.assertFalse((self.folder/'activation.json').exists())

    def test_explicit_demo_packet_keeps_all_caps_and_no_automatic_attempt(self):
        self.m['deployment']='DEMO';self.path.write_text(json.dumps(self.m))
        path=self.folder/'approval.json';approval=json.loads(path.read_text())
        approval['manifest_sha256']=auth.sha(self.path);path.write_text(json.dumps(approval))
        grant=rollback.LegacyAuthority(self.path)
        self.assertEqual(grant.m['deployment'],'DEMO')
        self.assertEqual(grant.m['caps'],rollback.CAPS)
        self.assertFalse(grant.attempted)
