import asyncio
from dataclasses import replace
import json
from pathlib import Path
import tempfile
import unittest
from uuid import uuid4
import httpx
import test_aiu03_query as fixture
import test_aiu04_engine as engine_fixture
from aiu04.context import Binding,ContextStore
from aiu04.guard import FakeReply,ScriptedClient,SyntheticBudget
from aiu04.engine import Engine
from aiu04.http import create_app


class HttpTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.q=fixture.QueryTests().view();self.rank=engine_fixture.Ranker(self.q)
        self.store=ContextStore(Path(self.temp.name)/'context.sqlite',create=True)
        self.budget=SyntheticBudget(Path(self.temp.name)/'synthetic.sqlite',create=True,cap='0.1')
        self.client=ScriptedClient([])
        self.binding=dict(owner_boundary='opaque-fixture',security_revision=1,engine_epoch='fixture-engine',config_epoch='fixture-config',catalog_version=self.q.version,publication_revision=6)
        self.auth={'Authorization':'Bearer '+'t'*43}
        self.app=create_app(token='t'*43,store=self.store,engine_epoch='fixture-engine',config_epoch='fixture-config',engine_factory=lambda b:Engine(
            store=self.store,query=self.q,ranker=self.rank,budget=self.budget,client=self.client,binding=b,catalog_fence=lambda b:b.publication_revision==6))

    def base(self):return dict(protocol_version=2,binding=self.binding,allowed_pricing_modes=['FIXED_VND'])

    def request(self,path,*,body=None,content=None,headers=None,method='POST'):
        async def run():
            async with httpx.AsyncClient(transport=httpx.ASGITransport(app=self.app),base_url='http://fixture') as client:
                return await client.request(method,path,json=body,content=content,headers=self.auth if headers is None else headers)
        return asyncio.run(run())

    def session(self):
        response=self.request('/chat/sessions',body=self.base());self.assertEqual(response.status_code,200)
        return response.json()['session_id']

    def turn(self,sid):return self.base()|dict(session_id=sid,client_turn_id=str(uuid4()),message='cần mug')

    def test_bootstrap_is_free_search_success_and_duplicate_no_replay(self):
        sid=self.session();self.assertFalse(self.client.calls)
        self.client.replies=[FakeReply('{"category":"mug"}'),engine_fixture.audit(self.q.details([fixture.ADMIN],['FIXED_VND']))]
        body=self.turn(sid);response=self.request('/chat',body=body)
        self.assertEqual(response.status_code,200);self.assertEqual(response.json()['outcome'],'SUCCESS')
        again=self.request('/chat',body=body)
        self.assertEqual(again.status_code,409);self.assertEqual(again.json()['error_code'],'TURN_ALREADY_COMMITTED')
        self.assertEqual(len(self.client.calls),2)

    def test_auth_missing_duplicate_and_origin_reject_before_body(self):
        for headers,status in [({},401),([('Authorization','Bearer '+'t'*43),('Authorization','Bearer '+'t'*43)],401),(self.auth|{'Origin':'http://fixture'},403)]:
            response=self.request('/chat',content=b'not-json',headers=headers)
            self.assertEqual(response.status_code,status)
        self.assertFalse(self.client.calls)

    def test_bounds_utf8_duplicate_unknown_fields_and_version(self):
        sid=self.session();valid=self.turn(sid)
        for body in [valid|{'extra':1},valid|{'protocol_version':3},valid|{'session_id':None},valid|{'message':'😀'*2001}]:
            self.assertEqual(self.request('/chat',body=body).status_code,422)
        headers=self.auth|{'Content-Type':'application/json'}
        for content in (b'{"protocol_version":2,"protocol_version":2}',b'\xff',b'{} trailing'):
            self.assertEqual(self.request('/chat',content=content,headers=headers).status_code,422)
        self.assertEqual(self.request('/chat',content=b'x'*32769,headers=headers).status_code,413)
        self.assertEqual(self.request('/chat',content=b'{}',headers=self.auth).status_code,415)
        self.assertFalse(self.client.calls)

    def test_owner_security_epoch_and_publication_mismatch_no_provider(self):
        sid=self.session()
        for field,value,status in [('owner_boundary','other-owner',409),('security_revision',2,409),('engine_epoch','old-engine',422),('publication_revision',7,409)]:
            body=self.turn(sid);body['binding']=self.binding|{field:value}
            self.assertEqual(self.request('/chat',body=body).status_code,status)
        self.assertFalse(self.client.calls)

    def test_failed_parser_502_and_unknown_provider_504_not_success(self):
        sid=self.session();self.client.replies=[FakeReply('broken')]
        response=self.request('/chat',body=self.turn(sid))
        self.assertEqual(response.status_code,502);self.assertEqual(response.json()['action'],'RETRY')
        self.client.replies=[TimeoutError()]
        body=self.turn(sid);response=self.request('/chat',body=body)
        self.assertEqual(response.status_code,504);self.assertEqual(response.json()['outcome'],'UNKNOWN')
        self.assertEqual(self.request('/chat',body=body).status_code,409)
        self.assertEqual(len(self.client.calls),2)

    def test_lifespan_cleanup_is_started_and_stopped_no_orphan(self):
        async def run():
            async with self.app.router.lifespan_context(self.app):
                self.assertTrue(self.app.state.cleanup.status()['running'])
        asyncio.run(run())
        self.assertFalse(self.app.state.cleanup.status()['running'])
        result=self.request('/chat/capabilities',method='GET')
        self.assertEqual(result.json()['provider_mode'],'SYNTHETIC_NO_PAID_GRANT')
