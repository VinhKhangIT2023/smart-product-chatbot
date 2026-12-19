"""Offline authorization tests. Every path/ledger/approval is an isolated fixture.

No production launcher, key, provider transport or real ledger is used.
"""
from contextlib import closing
from copy import deepcopy
from datetime import datetime,timedelta,timezone
from decimal import Decimal
import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4
from types import SimpleNamespace
from aiu04.context import Binding,ContextStore
from aiu04.guard import CallSpec,GuardError
from aiu04.needs import empty_state
from aiu04.provider import MODEL,ENDPOINT,CEILINGS,INPUT_BYTES
from aiu04.shared_accounting import create_fixture,SharedBudget
from aiu06.authorization import LiveGrant,RuntimeEvidence,ROLES,sha
import aiu06.authorization as auth


class AuthorizationTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.root=Path(self.temp.name)/'paid'/'fixture01';self.root.mkdir(parents=True)
        self.ledger=Path(self.temp.name)/'fixture-ledger.sqlite'
        self.now=datetime(2026,10,29,1,tzinfo=timezone.utc)
        create_fixture(self.ledger,lambda:self.now)
        with closing(sqlite3.connect(self.ledger)) as db,db:
            # Exercise the real-accounting code on a wholly synthetic database.
            db.execute('DROP TABLE fixture_identity')
            policy={name:hashlib.sha256(json.dumps(db.execute('SELECT * FROM '+name+' ORDER BY id').fetchall(),default=str,separators=(',',':')).encode()).hexdigest() for name in ('policy','standing_policy')}
        self.store=ContextStore(self.root/'context.sqlite',create=True)
        self.binding=Binding('fixture-owner',0,'fixture-engine','fixture-config',str(uuid4()),9)
        self.sid=self.store.create_session(self.binding,empty_state())
        self.messages=['fixture search','fixture update','xem thêm']
        files={role:dict(path=str(auth.AI/'integration/aiu06/authorization.py'),sha256=sha(auth.AI/'integration/aiu06/authorization.py')) for role in ROLES}
        for role,name in [('legacy_reader','standing_budget.py'),('legacy_entry','run_catalog_service_local.py')]:
            path=auth.AI/'System_ChatBox'/('src' if role=='legacy_reader' else 'scripts')/name
            files[role]=dict(path=str(path),sha256=sha(path))
        self.manifest=dict(schema='aiu06-paid-grant-v1',scope='AIU06_STAGING_ONLY',run_id='fixture01',ledger_path=str(self.ledger),context_path=str(self.root/'context.sqlite'),
            model=MODEL,endpoint=ENDPOINT,max_calls=5,max_usd='.08',max_metadata_gets=18,window_seconds=900,files=files,
            policy_hashes=policy,source_pins={p.relative_to(auth.PRODUCT).as_posix():sha(p) for p in auth.runtime_sources()},legacy_process=dict(pid=1),retained_python=[dict(pid=1)],runtime_receipts=dict(ai='fixture',web='fixture',bge='fixture'),baseline_reservations=[],
            cases=[dict(turn_id=str(uuid4()),message_sha256=hashlib.sha256(message.encode()).hexdigest(),modes=['FIXED_VND','USD_DERIVED'],phases=phases)
                for message,phases in zip(self.messages,[['extraction','verifier'],['extraction','verifier'],['verifier']])])
        self.path=self.root/'manifest.json';self.path.write_text(json.dumps(self.manifest),encoding='utf-8')
        self.approval=self.root/'approval.json';self.approval.write_text(json.dumps(dict(approved=True,scope='AIU06_PAID_SMOKE',manifest_sha256=sha(self.path),approved_at_utc=self.now.isoformat(),fixture_only=True)),encoding='utf-8')
        for target,value in [('PAID_ROOT',self.root.parent),('LEDGER',self.ledger)]:
            patcher=patch.object(auth,target,value);patcher.start();self.addCleanup(patcher.stop)
        self.evidence=RuntimeEvidence(self.manifest,None,None)
        patcher=patch.object(RuntimeEvidence,'verify');self.verify=patcher.start();self.addCleanup(patcher.stop)
        self.grant=LiveGrant(self.path,self.approval,self.evidence,clock=lambda:self.now)
        self.budget=SharedBudget(self.ledger,clock=lambda:self.now,authorize_live=self.grant);self.evidence.budget=self.budget
        self.grant.activate()
        (self.root/'owner.json').write_text(json.dumps(dict(manifest_sha256=sha(self.path),owner_sha256=hashlib.sha256(self.binding.owner_boundary.encode()).hexdigest(),sid_sha256=hashlib.sha256(self.sid.encode()).hexdigest(),security_revision=0)),encoding='utf-8')

    def case(self,index=0,*,binding=None,sid=None,message=None):
        c=self.manifest['cases'][index];sid=sid or self.sid;message=self.messages[index] if message is None else message
        self.store.claim(sid,binding or self.binding,c['turn_id'],hashlib.sha256(message.encode()).hexdigest())
        self.grant.authorize_turn(binding or self.binding,sid,c['turn_id'],message,c['modes'],c['phases'])
        return [CallSpec(p,input_bytes=INPUT_BYTES[p],output_tokens=CEILINGS[p],synthetic_bound=str(auth.BOUNDS[p])) for p in c['phases']]

    def body(self,phase='extraction'):
        return dict(model=MODEL,max_tokens=CEILINGS[phase],reasoning={'enabled':False},messages=[dict(role='user',content=json.dumps(dict(latest_user_message=self.messages[0])))],
            provider=dict(only=[ENDPOINT],order=[ENDPOINT],allow_fallbacks=False,require_parameters=True,data_collection='deny',max_price=dict(prompt=.04,completion=1.35,request=0,image=0)))

    def test_exact_window_atomic_reservation_dispatch_and_no_http_replay(self):
        specs=self.case();branch,ids=self.budget.reserve(specs,key_remaining='1')
        self.budget.dispatch(ids['extraction'],key_remaining='1')
        self.grant.before_http('POST','/chat/completions',self.body())
        with self.assertRaisesRegex(GuardError,'POST_NOT_APPROVED'):self.grant.before_http('POST','/chat/completions',self.body())
        self.budget.settle(ids['extraction'],'0.0001');self.budget.release(branch)
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'],'0')
        self.assertEqual(self.budget.summary()['branch_reserved_usd'],'0')

    def test_expiry_blocks_spend_but_allows_settlement_release(self):
        branch,ids=self.budget.reserve(self.case(),key_remaining='1');self.budget.dispatch(ids['extraction'],key_remaining='1')
        self.now+=timedelta(seconds=901)
        with self.assertRaisesRegex(GuardError,'WINDOW_CLOSED'):self.budget.dispatch(ids['verifier'],key_remaining='1')
        self.budget.settle(ids['extraction'],'0.0001');self.budget.release(branch)
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'],'0')

    def test_revocation_blocks_metadata_but_cleanup_remains_available(self):
        branch,ids=self.budget.reserve(self.case(),key_remaining='1')
        self.approval.write_text('{}',encoding='utf-8')
        with self.assertRaisesRegex(GuardError,'EXACT_APPROVAL_REQUIRED'):self.grant.before_http('GET','/key',None)
        self.budget.release(branch);self.assertEqual(self.budget.summary()['branch_reserved_usd'],'0')

    def test_metadata_allowlist_cap_and_unscoped_http(self):
        with self.assertRaisesRegex(GuardError,'HTTP_SCOPE_REQUIRED'):self.grant.before_http('GET','/key',None)
        with self.grant.startup_metadata():
            with self.assertRaisesRegex(GuardError,'METADATA_SCOPE'):self.grant.before_http('GET','/credits',None)
            for _ in range(18):self.grant.before_http('GET','/key',None)
            with self.assertRaisesRegex(GuardError,'METADATA_SCOPE'):self.grant.before_http('GET','/key',None)
            with self.assertRaisesRegex(GuardError,'HTTP_NOT_APPROVED'):self.grant.before_http('POST','/chat/completions',self.body())

    def test_wrong_message_owner_and_unclaimed_case_cannot_spend(self):
        with self.assertRaisesRegex(GuardError,'CASE_NOT_APPROVED'):self.case(message='changed prompt')
        self.grant.clear_turn()
        c=self.manifest['cases'][1]
        with self.assertRaisesRegex(GuardError,'ALREADY_USED_OR_UNCLAIMED'):self.grant.authorize_turn(self.binding,self.sid,c['turn_id'],self.messages[1],c['modes'],c['phases'])
        arm=json.loads((self.root/'owner.json').read_text());arm['owner_sha256']='0'*64;(self.root/'owner.json').write_text(json.dumps(arm))
        with self.assertRaisesRegex(GuardError,'OWNER_NOT_ARMED'):self.grant.authorize_turn(self.binding,self.sid,c['turn_id'],self.messages[1],c['modes'],c['phases'])

    def test_changed_policy_and_provider_body_fail_closed(self):
        specs=self.case()
        with closing(sqlite3.connect(self.ledger)) as db,db:db.execute("UPDATE standing_policy SET approval_sha256='changed-fixture-receipt'")
        with self.assertRaisesRegex(GuardError,'STANDING_POLICY_CHANGED'):self.budget.reserve(specs,key_remaining='1')
        with closing(sqlite3.connect(self.ledger)) as db,db:db.execute("UPDATE standing_policy SET approval_sha256='SYNTHETIC_NO_PAID_GRANT'")
        branch,ids=self.budget.reserve(specs,key_remaining='1');self.budget.dispatch(ids['extraction'],key_remaining='1')
        for mutation in ('fallback','model','price','message'):
            body=self.body()
            if mutation=='fallback':body['provider']['allow_fallbacks']=True
            if mutation=='model':body['model']='other'
            if mutation=='price':body['provider']['max_price']['completion']=2
            if mutation=='message':body['messages'][0]['content']=json.dumps(dict(latest_user_message='changed'))
            with self.subTest(mutation=mutation),self.assertRaises(GuardError):self.grant.before_http('POST','/chat/completions',body)
        self.assertEqual(self.grant.posts,0)

    def test_unknown_blocks_future_dispatch_and_keeps_liability(self):
        branch,ids=self.budget.reserve(self.case(),key_remaining='1');self.budget.dispatch(ids['extraction'],key_remaining='1');self.budget.unknown(ids['extraction'])
        with self.assertRaisesRegex(GuardError,'LEDGER_DRAIN'):self.budget.dispatch(ids['verifier'],key_remaining='1')
        self.budget.release(branch);self.assertEqual(Decimal(self.budget.summary()['unresolved_reserved_usd']),Decimal('.014'))

    def test_manifest_drift_and_activation_replay_are_rejected(self):
        with self.assertRaises(FileExistsError):self.grant.activate()
        self.path.write_text(self.path.read_text()+' ',encoding='utf-8')
        with self.assertRaisesRegex(GuardError,'MANIFEST_CHANGED'):self.grant.prepare_spend()

    def test_count_cap_is_durable_in_ledger_not_only_memory_counter(self):
        specs=self.case()
        with closing(sqlite3.connect(self.ledger)) as db,db:
            for i in range(4):db.execute("INSERT INTO aiu04_reservations VALUES(?,?,'verifier','.016','SETTLED',NULL,'2026-10-29')",(str(i),'synthetic-prior'))
        with self.assertRaisesRegex(GuardError,'CAP_EXHAUSTED'):self.budget.reserve(specs,key_remaining='1')

    def test_plan_cannot_increase_tokens_or_skip_branch_reservation(self):
        specs=self.case()
        with self.assertRaisesRegex(GuardError,'PLAN_CHANGED'):self.budget.reserve(specs[:1],key_remaining='1')
        changed=[CallSpec('extraction',input_bytes=48*1024,output_tokens=1801,synthetic_bound='.014'),specs[1]]
        with self.assertRaisesRegex(GuardError,'BOUNDS_CHANGED'):self.budget.reserve(changed,key_remaining='1')

    def test_writer_lock_does_not_run_heavy_runtime_evidence(self):
        specs=self.case();self.verify.reset_mock();branch,ids=self.budget.reserve(specs,key_remaining='1')
        self.assertEqual(self.verify.call_count,1)
        self.verify.reset_mock();self.budget.dispatch(ids['extraction'],key_remaining='1');self.assertEqual(self.verify.call_count,1)

    def test_http_composition_cannot_accept_boolean_or_callable_grant(self):
        from aiu04.http import create_app
        for fake in (True,lambda:None,SimpleNamespace()):
            with self.subTest(fake=type(fake).__name__),self.assertRaisesRegex(ValueError,'CONCRETE_GRANT_REQUIRED'):
                create_app(token='t'*43,store=self.store,engine_factory=lambda _:None,engine_epoch='fixture',config_epoch='fixture',composition='BGE_LIVE',live_grant=fake)


class RuntimeEvidenceTests(unittest.TestCase):
    def test_native_pid_files_receipts_pointer_proof_and_warm_worker_are_checked(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);path=root/'source.txt';path.write_text('fixture source')
            pid=__import__('os').getpid();stamp=auth.process_time(pid)
            started=(datetime(1601,1,1,tzinfo=timezone.utc)+timedelta(microseconds=stamp)).isoformat()
            receipt=root/'ai.json';receipt.write_text(json.dumps(dict(pid=pid,started_at_utc=started,launcher_pid=pid,launcher_started_at_utc=started)))
            proof=root/'tmp/aiu-staging/aiu03/artifacts/fixture/proof.json';proof.parent.mkdir(parents=True);proof.write_text('{}')
            pointer=dict(active_version='fixture-version',manifest_sha256='a'*64,revision=9)
            self.assertIn(pid,auth.python_processes())
            m=dict(files=dict(fixture=dict(path=str(path),sha256=sha(path))),source_pins={path.relative_to(auth.PRODUCT).as_posix():sha(path)},retained_python=[],legacy_process=dict(pid=pid,started_at_utc=started),runtime_receipts=dict(ai=str(receipt)),
                catalog=dict(version='fixture-version',manifest_sha256='a'*64,ai_revision=9,proof_path=str(proof),proof_sha256=sha(proof)),bge_identity=dict(fixture=True))
            worker=SimpleNamespace(identity=dict(fixture=True),ready=lambda:True)
            evidence=RuntimeEvidence(m,SimpleNamespace(pointer=lambda:pointer),worker)
            with patch.object(auth,'AI',root),patch.object(auth,'runtime_sources',return_value={path}),patch.object(auth,'python_processes',return_value={pid:0}) as processes:
                evidence.verify(need_web=True)
                processes.return_value={pid:0,999999:0}
                with self.assertRaisesRegex(GuardError,'UNREVIEWED_PYTHON_CALLER'):evidence.verify(need_web=True)
                processes.return_value={pid:0}
                pointer['revision']=10
                with self.assertRaisesRegex(GuardError,'CATALOG_CHANGED'):evidence.verify(need_web=True)
                pointer['revision']=9;worker.ready=lambda:False
                with self.assertRaisesRegex(GuardError,'BGE_NOT_READY'):evidence.verify(need_web=True)
                worker.ready=lambda:True;path.write_text('changed')
                with self.assertRaisesRegex(GuardError,'SOURCE_SET_CHANGED'):evidence.verify(need_web=True)

