import asyncio
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime,timezone
from decimal import Decimal
import json
from pathlib import Path
import tempfile
import threading
import time
import unittest
from uuid import uuid4
import httpx
import test_aiu03_query as query_fixture
import test_aiu04_engine as engine_fixture
from test_aiu04_provider import metadata
from aiu04.context import Binding,ContextStore,ContextError
from aiu04.engine import Engine
from aiu04.guard import GuardError,CallSpec
from aiu04.provider import OpenRouterClient,MODEL,PROVIDER_NAME,ENDPOINT
from aiu04.shared_accounting import SharedBudget,create_fixture
from aiu04.http import create_app
from src.development_budget import BudgetBlocked, ENDPOINT as LEGACY_ENDPOINT


def legacy_metadata():
    value=metadata();value['endpoints'][0]['tag']=LEGACY_ENDPOINT;return value


class IntegratedAccountingTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        root=Path(self.temp.name);self.now=datetime(2026,10,28,tzinfo=timezone.utc)
        create_fixture(root/'shared.sqlite',lambda:self.now)
        # Exercise the general production accounting class, not a fixture-only
        # implementation, on an explicitly labeled synthetic database.
        self.budget=SharedBudget(root/'shared.sqlite',clock=lambda:self.now)
        self.store=ContextStore(root/'context.sqlite',create=True)
        self.q=query_fixture.QueryTests().view();self.rank=engine_fixture.Ranker(self.q)
        self.requests=[];self.key='1';self.fault=None;self.posts=0;self.on_post=None
        self.binding=Binding('opaque-fixture',1,'cpu-closure','closure-config',self.q.version,6)
        self.client=OpenRouterClient(transport=httpx.MockTransport(self.handler));self.addCleanup(self.client.close)
        self.engine=self.make_engine(self.binding);self.sid=self.engine.new_session()

    def make_engine(self,binding):
        return Engine(store=self.store,query=self.q,ranker=self.rank,budget=self.budget,client=self.client,binding=binding,catalog_fence=lambda b:True)

    def handler(self,request):
        self.requests.append((request.method,request.url.path))
        if request.url.path.endswith('/key'):
            return httpx.Response(200,json={'data':dict(limit='2',limit_remaining=self.key,is_management_key=False)})
        if request.url.path.endswith('/endpoints'):
            value=metadata()
            if self.fault=='metadata':value['endpoints'][0]['tag']='other'
            return httpx.Response(200,json={'data':value})
        self.assertEqual(request.url.path,'/api/v1/chat/completions')
        self.posts+=1;body=json.loads(request.content)
        self.assertEqual(body['model'],MODEL)
        self.assertEqual(body['provider']['only'],[ENDPOINT]);self.assertFalse(body['provider']['allow_fallbacks'])
        self.assertEqual(body['reasoning'],{'enabled':False})
        phase='extraction' if body['max_tokens']==1800 else 'verifier'
        if self.on_post:self.on_post(phase,body)
        if self.fault==phase:raise httpx.ReadTimeout('synthetic timeout')
        if phase=='extraction':content='broken' if self.fault=='parser' else '{"category":"mug"}'
        else:
            data=json.loads(body['messages'][-1]['content'])
            self.assertEqual(data['products'][0]['effective_price_vnd'],25000)
            self.assertNotIn('price',data['products'][0])
            content=engine_fixture.audit(self.q.details([query_fixture.ADMIN],['FIXED_VND'])).content
        cost='0.03' if self.fault=='cost' else '0.0001'
        if self.fault=='quota' and phase=='extraction':self.key='0.010'
        result=dict(id='gen-fixture-'+str(self.posts),model=MODEL,provider=PROVIDER_NAME,choices=[dict(message=dict(content=content))],
            usage=dict(prompt_tokens=70000 if self.fault=='large_usage' else 100,completion_tokens=100,cost=cost))
        if self.fault=='identity':result['provider']='Other'
        return httpx.Response(200,json=result)

    def execute(self):return self.engine.execute(self.sid,str(uuid4()),'cần mug',['FIXED_VND'])

    def test_engine_general_adapter_shared_accounting_usage_and_old_rows_preserved(self):
        with self.budget.legacy._connect() as db:
            db.execute("INSERT INTO calls VALUES('SYNTHETIC_OLD','UNKNOWN','0.012',NULL)")
            old=db.execute("SELECT * FROM calls WHERE request_id='SYNTHETIC_OLD'").fetchone()
        seen=[]
        def observe(phase,body):
            summary=self.budget.summary()
            if phase=='extraction':seen.append(Decimal(summary['branch_reserved_usd'])+Decimal(summary['unresolved_reserved_usd']))
        self.on_post=observe
        result=self.execute()
        self.assertEqual(result['outcome'],'SUCCESS');self.assertEqual(seen,[Decimal('0.030')])
        self.assertEqual([u['phase'] for u in result['trace']['provider_usage']],['extraction','verifier'])
        self.assertEqual(result['trace']['provider_usage'][1]['generation_id'],'gen-fixture-2')
        with self.budget.legacy._connect() as db:
            self.assertEqual(db.execute("SELECT * FROM calls WHERE request_id='SYNTHETIC_OLD'").fetchone(),old)
            self.assertEqual(db.execute('SELECT state FROM aiu04_reservations').fetchall(),[('SETTLED',),('SETTLED',)])
            safe=[json.loads(r[0]) for r in db.execute('SELECT observation_json FROM standing_calls')]
            self.assertTrue(all('prompt' not in r and r['state']=='COMPLETED' for r in safe))
        self.assertEqual(self.budget.summary()['actual_reported_usd'],'0.0002')

    def test_branch_quota_before_dispatch_no_post_and_no_calls(self):
        self.key='0.029';result=self.execute()
        self.assertEqual(result['outcome'],'REJECTED');self.assertEqual(self.posts,0)
        with self.budget.legacy._connect() as db:self.assertEqual(db.execute('SELECT COUNT(*) FROM calls').fetchone()[0],0)

    def test_quota_between_calls_releases_only_verifier_and_does_not_commit(self):
        self.fault='quota';result=self.execute()
        self.assertEqual(result['outcome'],'FAILED');self.assertEqual(self.posts,1)
        self.assertEqual(self.store.load(self.sid,self.binding)[1],0)
        with self.budget.legacy._connect() as db:
            self.assertEqual(db.execute('SELECT state FROM calls').fetchall(),[('COMPLETED',)])
            self.assertEqual(db.execute('SELECT state FROM aiu04_reservations').fetchall(),[('SETTLED',),('RELEASED',)])

    def test_verifier_timeout_keeps_liability_restart_and_no_replay(self):
        self.fault='verifier';tid=str(uuid4())
        result=self.engine.execute(self.sid,tid,'cần mug',['FIXED_VND'])
        self.assertEqual(result['outcome'],'UNKNOWN');self.assertEqual(self.posts,2)
        reopened=SharedBudget(self.budget.path,clock=lambda:self.now)
        self.assertEqual(reopened.summary()['unresolved_reserved_usd'],'0.016')
        with self.assertRaisesRegex(ContextError,'TURN_ALREADY_UNKNOWN'):
            self.engine.execute(self.sid,tid,'cần mug',['FIXED_VND'])
        self.assertEqual(self.posts,2)

    def test_settled_parse_failure_is_failed_and_unused_call_is_released(self):
        self.fault='parser';result=self.execute()
        self.assertEqual(result['outcome'],'FAILED');self.assertEqual(self.posts,1)
        self.assertEqual(self.budget.summary()['branch_reserved_usd'],'0')
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'],'0')

    def test_wrong_provider_retains_unknown_and_never_falls_back(self):
        self.fault='identity';result=self.execute()
        self.assertEqual(result['outcome'],'UNKNOWN');self.assertEqual(self.posts,1)
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'],'0.014')

    def test_reported_cost_over_bound_stops_next_branch(self):
        self.fault='cost';result=self.execute()
        self.assertEqual(result['outcome'],'UNKNOWN');self.assertTrue(self.budget.summary()['unsafe_cost'])
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'],'0.03')
        self.sid=self.engine.new_session();self.fault=None
        self.assertEqual(self.execute()['outcome'],'REJECTED');self.assertEqual(self.posts,1)

    def test_whole_context_usage_is_not_confused_with_utf8_input_bound(self):
        self.fault='large_usage';result=self.execute()
        self.assertEqual(result['outcome'],'SUCCESS')
        self.assertEqual(result['trace']['provider_usage'][0]['prompt_tokens'],70000)

    def test_bad_metadata_never_dispatches_or_creates_call(self):
        self.fault='metadata';self.assertEqual(self.execute()['outcome'],'REJECTED');self.assertEqual(self.posts,0)

    def test_compatible_legacy_reader_accounts_new_branch_key_holds(self):
        specs=[CallSpec('extraction',synthetic_bound='0.014'),CallSpec('verifier',synthetic_bound='0.016')]
        self.budget.reserve(specs,key_remaining='1')
        key=dict(limit='2',limit_remaining='0.035')
        with self.assertRaisesRegex(BudgetBlocked,'KEY_QUOTA_NOT_READY'):
            self.budget.compatible_reader.reserve(key,legacy_metadata())
        with self.assertRaisesRegex(BudgetBlocked,'COMPATIBLE_READER_REQUIRED'):
            self.budget.legacy.reserve(key,metadata())

    def test_legacy_claim_and_new_branch_share_atomic_caps(self):
        self.budget.compatible_reader.reserve(dict(limit='2',limit_remaining='1'),legacy_metadata())
        specs=[CallSpec('extraction',synthetic_bound='0.014'),CallSpec('verifier',synthetic_bound='0.016')]
        def reserve(_):
            try:self.budget.reserve(specs,key_remaining='1');return True
            except BudgetBlocked:return False
        with ThreadPoolExecutor(max_workers=8) as pool:results=list(pool.map(reserve,range(15)))
        self.assertEqual(sum(results),9)
        self.assertEqual(Decimal(self.budget.summary()['branch_reserved_usd']),Decimal('.270'))

    def test_full_http_flow_uses_general_shared_pipeline(self):
        app=create_app(token='t'*43,store=self.store,engine_factory=self.make_engine,engine_epoch=self.binding.engine_epoch,config_epoch=self.binding.config_epoch)
        body=dict(protocol_version=2,binding=dict(owner_boundary=self.binding.owner_boundary,security_revision=1,engine_epoch=self.binding.engine_epoch,
            config_epoch=self.binding.config_epoch,catalog_version=self.q.version,publication_revision=6),allowed_pricing_modes=['FIXED_VND'],session_id=self.sid,client_turn_id=str(uuid4()),message='cần mug')
        async def run():
            async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),base_url='http://fixture') as client:
                return await client.post('/chat',json=body,headers={'Authorization':'Bearer '+'t'*43})
        response=asyncio.run(run());self.assertEqual(response.status_code,200)
        self.assertEqual(len(response.json()['trace']['provider_usage']),2)

    def test_live_factories_default_closed_and_missing_schema_is_not_created(self):
        with self.assertRaisesRegex(GuardError,'AIU06_LIVE_GATE_REQUIRED'):OpenRouterClient()
        path=Path(self.temp.name)/'unlabeled.sqlite';path.touch()
        with self.assertRaisesRegex(BudgetBlocked,'REAL_LEDGER_NOT_AUTHORIZED'):SharedBudget(path)
        self.assertEqual(path.stat().st_size,0)

    def test_crash_after_cost_settle_before_companion_marker_no_double_accounting(self):
        def crash(rid,cost):
            with self.budget.legacy._connect() as db:
                call=db.execute('SELECT call_id FROM aiu04_reservations WHERE id=?',(rid,)).fetchone()[0]
            self.budget.legacy.complete(call,cost)
            raise OSError('synthetic crash after cost commit')
        self.budget.settle=crash
        result=self.execute()
        self.assertEqual(result['outcome'],'FAILED');self.assertEqual(self.posts,1)
        self.assertEqual(self.budget.summary()['actual_reported_usd'],'0.0001')
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'],'0')
        self.assertEqual(self.store.load(self.sid,self.binding)[1],0)

    def test_crash_after_dispatch_marker_before_transport_keeps_hold_without_post(self):
        original=self.budget.dispatch
        def crash(*args,**kwargs):
            original(*args,**kwargs)
            raise OSError('synthetic crash after dispatch marker')
        self.budget.dispatch=crash
        result=self.execute()
        self.assertEqual(result['outcome'],'REJECTED');self.assertEqual(self.posts,0)
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'],'0.014')
        self.assertEqual(self.budget.summary()['branch_reserved_usd'],'0')

    def test_unknown_record_write_failure_still_keeps_claimed_reservation(self):
        self.fault='extraction'
        self.budget.unknown=lambda rid:(_ for _ in ()).throw(OSError('synthetic ledger unavailable'))
        result=self.execute()
        self.assertEqual(result['outcome'],'UNKNOWN');self.assertEqual(self.posts,1)
        self.assertEqual(self.budget.summary()['unresolved_reserved_usd'],'0.014')

    def test_metadata_stream_bound_rejects_before_any_inference(self):
        self.client.close()
        self.client=OpenRouterClient(transport=httpx.MockTransport(lambda r:httpx.Response(200,content=b'x'*(1024*1024+1))))
        self.addCleanup(self.client.close);self.engine=self.make_engine(self.binding)
        result=self.execute()
        self.assertEqual(result['outcome'],'REJECTED');self.assertEqual(result['error_code'],'PROVIDER_BODY_BOUND')
        self.assertEqual(self.budget.summary()['claims'],0)

    def test_provider_ticket_cannot_be_consumed_twice(self):
        prepared=self.client.prepare('extraction',timeout=90)
        args=dict(output_tokens=1800,timeout=90,prepared=prepared)
        self.client.dispatch('extraction',[dict(role='user',content='fixture')],**args)
        with self.assertRaisesRegex(GuardError,'PROVIDER_PREFLIGHT_REQUIRED'):
            self.client.dispatch('extraction',[dict(role='user',content='fixture')],**args)
        self.assertEqual(self.posts,1)
