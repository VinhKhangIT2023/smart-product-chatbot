"""Extraction diagnostic scope and accounting on isolated SQLite fixtures."""
from contextlib import closing
from copy import deepcopy
from datetime import datetime,timedelta,timezone
import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4

from aiu04.context import Binding,ContextStore
from aiu04.guard import CallSpec,GuardError
from aiu04.needs import empty_state
from aiu04.shared_accounting import SharedBudget,create_fixture
from aiu04.provider import MODEL,ENDPOINT
import aiu06.authorization as auth
import aiu06.extraction_probe as probe


class ExtractionProbeTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.root=Path(self.temp.name)/'paid/fixture01';self.root.mkdir(parents=True)
        self.ledger=Path(self.temp.name)/'fixture-ledger.sqlite'
        self.now=datetime(2026,10,29,5,tzinfo=timezone.utc)
        create_fixture(self.ledger,lambda:self.now)
        with closing(sqlite3.connect(self.ledger)) as db,db:
            db.execute('DROP TABLE fixture_identity')
            policies={name:hashlib.sha256(json.dumps(db.execute('SELECT * FROM '+name+' ORDER BY id').fetchall(),default=str,separators=(',',':')).encode()).hexdigest() for name in ('policy','standing_policy')}
        self.store=ContextStore(self.root/'context.sqlite',create=True)
        self.binding=Binding('fixture-owner',0,'fixture-engine','diagnostic-only',str(uuid4()),11)
        self.sid=self.store.create_session(self.binding,empty_state());self.message='fixture search'
        files={name:dict(path=str(path),sha256=auth.sha(path)) for name,path in dict(reader=auth.AI/'System_ChatBox/src/standing_budget.py',entry=auth.AI/'System_ChatBox/scripts/run_catalog_service_local.py').items()}
        self.manifest=dict(schema='aiu06-extraction-grant-v1',scope='EXTRACTION_DIAGNOSTIC_ONLY',run_id='fixture01',model=MODEL,endpoint=ENDPOINT,
            max_calls=1,max_usd='.014',max_metadata_gets=4,window_seconds=300,local_models=[],web=False,full_e2e=False,
            process_memory_limit_bytes=probe.PROCESS_LIMIT,host_headroom_bytes=probe.HOST_HEADROOM,
            source_pins={p.relative_to(auth.PRODUCT).as_posix():auth.sha(p) for p in probe.source_paths()},
            ledger_path=str(self.ledger),context_path=str(self.root/'context.sqlite'),runner_receipt=str(self.root/'runner.json'),
            policy_hashes=policies,baseline_reservations=[],retained_python=[dict(pid=p) for p in (1,2,3)],legacy_files=files,
            cases=[dict(turn_id=str(uuid4()),message_sha256=hashlib.sha256(self.message.encode()).hexdigest(),phases=['extraction'],modes=['FIXED_VND','USD_DERIVED'])])
        self.path=self.root/'manifest.json';self.approval=self.root/'approval.json'
        for module in (auth,probe):
            for name,value in [('LEDGER',self.ledger),('PAID_ROOT',self.root.parent)]:
                patcher=patch.object(module,name,value);patcher.start();self.addCleanup(patcher.stop)
        patcher=patch.object(probe.ExtractionEvidence,'verify');self.verify=patcher.start();self.addCleanup(patcher.stop)
        self.write_plan();self.grant=self.make_grant()
        self.budget=SharedBudget(self.ledger,clock=lambda:self.now,authorize_live=self.grant);self.grant.evidence.budget=self.budget
        self.grant.activate()
        (self.root/'owner.json').write_text(json.dumps(dict(manifest_sha256=auth.sha(self.path),owner_sha256=hashlib.sha256(self.binding.owner_boundary.encode()).hexdigest(),sid_sha256=hashlib.sha256(self.sid.encode()).hexdigest(),security_revision=0)),encoding='utf-8')

    def write_plan(self):
        self.path.write_text(json.dumps(self.manifest),encoding='utf-8')
        self.approval.write_text(json.dumps(dict(approved=True,scope='AIU06_EXTRACTION_PROBE',manifest_sha256=auth.sha(self.path),approved_at_utc=self.now.isoformat(),fixture_only=True)),encoding='utf-8')

    def make_grant(self):
        return probe.ExtractionGrant(self.path,self.approval,probe.ExtractionEvidence(self.manifest),clock=lambda:self.now)

    def claim(self):
        case=self.manifest['cases'][0]
        self.store.claim(self.sid,self.binding,case['turn_id'],case['message_sha256'])
        self.grant.authorize_turn(self.binding,self.sid,case['turn_id'],self.message,case['modes'],case['phases'])
        return [CallSpec('extraction',input_bytes=48*1024,output_tokens=1800,synthetic_bound='.014')]

    def test_old_paid_receipt_cannot_authorize_small_probe(self):
        receipt=json.loads(self.approval.read_text());receipt['scope']='AIU06_PAID_SMOKE'
        self.approval.write_text(json.dumps(receipt))
        with self.assertRaisesRegex(GuardError,'PROBE_EXACT_APPROVAL_REQUIRED'):self.make_grant()

    def test_scope_cannot_expand_into_web_bge_verifier_or_extra_call(self):
        original=deepcopy(self.manifest)
        changes=[('max_calls',2),('max_usd','.015'),('max_metadata_gets',5),('window_seconds',301),('local_models',['BGE']),('web',True),('full_e2e',True),('host_headroom_bytes',0)]
        for key,value in changes:
            with self.subTest(key=key):
                self.manifest=deepcopy(original);self.manifest[key]=value;self.write_plan()
                with self.assertRaises(GuardError):self.make_grant()
        self.manifest=deepcopy(original);self.manifest['cases'][0]['phases']=['extraction','verifier'];self.write_plan()
        with self.assertRaisesRegex(GuardError,'PROBE_CASE_INVALID'):self.make_grant()

    def test_diagnostic_grant_cannot_enable_full_product_http(self):
        from aiu04.http import create_app
        with self.assertRaisesRegex(ValueError,'CONCRETE_GRANT_REQUIRED'):
            create_app(token='t'*43,store=self.store,engine_factory=lambda _:None,engine_epoch='fixture',config_epoch='fixture',composition='BGE_LIVE',live_grant=self.grant)

    def test_one_extraction_reservation_dispatch_settle_and_replay_fence(self):
        branch,ids=self.budget.reserve(self.claim(),key_remaining='1')
        self.assertEqual(set(ids),{'extraction'})
        self.budget.dispatch(ids['extraction'],key_remaining='1')
        body=dict(model=MODEL,max_tokens=1800,reasoning={'enabled':False},messages=[dict(role='user',content=json.dumps(dict(latest_user_message=self.message)))],
            provider=dict(only=[ENDPOINT],order=[ENDPOINT],allow_fallbacks=False,require_parameters=True,data_collection='deny',max_price=dict(prompt=.04,completion=1.35,request=0,image=0)))
        self.grant.before_http('POST','/chat/completions',body)
        with self.assertRaisesRegex(GuardError,'POST_NOT_APPROVED'):self.grant.before_http('POST','/chat/completions',body)
        self.budget.settle(ids['extraction'],'.0001');self.budget.release(branch)
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'],'0')
        self.assertEqual(self.budget.summary()['branch_reserved_usd'],'0')
        self.store.finish(self.sid,self.binding,self.manifest['cases'][0]['turn_id'],0,outcome='FAILED')
        with self.assertRaisesRegex(GuardError,'ALREADY_USED_OR_UNCLAIMED'):
            self.grant.authorize_turn(self.binding,self.sid,self.manifest['cases'][0]['turn_id'],self.message,['FIXED_VND','USD_DERIVED'],['extraction'])

    def test_four_metadata_requests_and_expiry_preserve_cleanup(self):
        specs=self.claim()
        for _ in range(4):self.grant.before_http('GET','/key',None)
        with self.assertRaisesRegex(GuardError,'METADATA_SCOPE_EXHAUSTED'):self.grant.before_http('GET','/key',None)
        branch,ids=self.budget.reserve(specs,key_remaining='1');self.budget.dispatch(ids['extraction'],key_remaining='1')
        self.now+=timedelta(seconds=301)
        with self.assertRaisesRegex(GuardError,'WINDOW_CLOSED'):self.grant.prepare_spend()
        self.budget.settle(ids['extraction'],'.0001');self.budget.release(branch)
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'],'0')

    def test_resource_measurement_does_not_import_model_libraries(self):
        import sys
        # The broad retrieval suite already imports numpy. Check this helper's
        # imports; the separate audited mock process proves an entirely clean run.
        before=probe.HEAVY_MODULES & {name.split('.')[0] for name in sys.modules}
        state=probe.resource_state()
        self.assertGreater(state['peak_working_set_bytes'],0)
        self.assertEqual(probe.HEAVY_MODULES & {name.split('.')[0] for name in sys.modules},before)
