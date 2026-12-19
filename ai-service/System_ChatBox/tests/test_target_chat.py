"""Source handler + target dispatch tests; synthetic providers, no SQL/LLM."""
from copy import deepcopy
from datetime import timedelta
from decimal import Decimal
import importlib.util
import io
import json
import os
from pathlib import Path
from contextlib import redirect_stdout
from types import SimpleNamespace
import unittest
from unittest.mock import Mock,patch
from uuid import uuid4

os.environ['PYTHON_DOTENV_DISABLED']='1'
os.environ['QWEN_API_KEY']=''
import main as source
from src import need_extractor
from src.catalog_query import candidate,budget
from src.catalog_store import CatalogConflict
from src.catalog_validation import CatalogInvalid,eligible,validate_manifest,validate_product
from src.chat_binding import CURRENT,ChatBinding,ChatUnavailable
from src.session_manager import SessionManager,NextAction
from src.target_chat import Generation,TargetChat,chat_input,mount_chat
from src.catalog_sync import create_catalog_app
from tests.test_catalog_validation import NOW,manifest,product,wire


class FakeProvider:
    def __init__(self):
        self.calls=[];self.extraction={};self.reply='Phản hồi tổng hợp để kiểm.'
        self.failure=None;self.claims=0;self.unresolved=0;self.preflights=0
        self.chat=SimpleNamespace(completions=SimpleNamespace(create=self.create))

    def preflight(self):
        self.preflights+=1
        return dict(whole_context_reserved_usd='0.012',batch=dict(claims=self.claims,max_requests=20,budget_usd='0.10',actual_reported_usd='0',unresolved=self.unresolved))

    def create(self,**kwargs):
        self.calls.append(kwargs);self.claims+=1
        if self.failure=='all' or self.failure=='reply' and kwargs['max_tokens']==600:raise RuntimeError('private provider diagnostic')
        value=json.dumps(self.extraction) if kwargs['max_tokens']==500 else self.reply
        return SimpleNamespace(choices=[SimpleNamespace(message=SimpleNamespace(content=value))])


class FakeQuery:
    def __init__(self,manifest,products):
        self.manifest=manifest;self.products=products;self.calls=[];self.now=NOW
        self.store=SimpleNamespace(clock=lambda:self.now)

    def filter(self,slots,hard,modes,limit=30):
        self.calls.append((deepcopy(slots),set(hard),tuple(modes)))
        result=[]
        for p in self.products:
            if not eligible(p,modes,self.manifest.fx,self.now):continue
            if slots.get('price_range'):
                lo,hi=budget(slots['price_range'])
                if not lo<=p.price_vnd<=hi:continue
            result.append(candidate(p))
        return result[:limit]

    def price_stats(self,category,modes):
        found=self.filter({},set(),modes)
        if not found:return None
        values=[p['effective_price_vnd'] for p in found]
        return dict(min_vnd=min(values),max_vnd=max(values),avg_vnd=sum(map(Decimal,values))/len(values))


class FakeMatching:
    def __init__(self,products):self.products={p.id:p for p in products}
    def rank(self,candidates,slots,modes,top_k=5,extra_signals=None):
        return [dict(p,_similarity_score=.5) for p in candidates[:top_k]]


class TargetChatTests(unittest.TestCase):
    def setUp(self):
        self.version=str(uuid4());m=validate_manifest(wire(manifest(b'fixture')),NOW)
        usd=validate_product(product(),m)
        fixed=product();fixed['product_id']=fixed['attributes']['product_id']='B000000002'
        fixed.update(pricing_mode='FIXED_VND',effective_price_vnd=26000,fx_snapshot_id=None)
        fixed=validate_product(fixed,m)
        stopped=product();stopped['product_id']=stopped['attributes']['product_id']='B000000003';stopped['sellable']=False
        stopped=validate_product(stopped,m)
        self.products=[usd,fixed,stopped]
        self.query=FakeQuery(m,self.products);self.matching=FakeMatching(self.products)
        self.generation=Generation(self.version,1,m,self.matching,self.query)
        self.registry=Mock();self.registry.current.return_value=self.generation
        self.provider=FakeProvider();self.target=TargetChat(self.registry,source,self.provider)
        self.provider.extraction={'category':'cốc cà phê'}

    def request(self,sid=None,modes=('USD_DERIVED','FIXED_VND'),message='Tin nhắn tổng hợp'):
        return dict(message=message,session_id=sid,catalog_version=self.version,modes=modes)

    def call(self,sid=None,**kwargs):return json.loads(self.target.execute(self.request(sid,**kwargs)))

    def searching(self,slots=None):
        manager=SessionManager();state=manager.create_session();state.size_space_asked=True;state.soft_slots_asked=2
        state.slots.update(category='cốc cà phê',**(slots or {}))
        self.target._sessions[state.session_id]=(self.version,1,state)
        return state.session_id

    def test_same_context_source_actions_null_keeps_hard_accumulates(self):
        first=self.call();sid=first['session_id']
        self.assertEqual(first['action'],'ASK_HARD_SLOT')
        self.provider.extraction={'price_range':'0-500000','brand':'Ken Store','hard_constraints':['brand']}
        second=self.call(sid);self.assertEqual(second['session_id'],sid)
        self.provider.extraction={'brand':None,'hard_constraints':[]}
        self.call(sid)
        state=self.target._sessions[sid][2]
        self.assertEqual(state.turn_count,3);self.assertEqual(state.slots['brand'],'Ken Store')
        self.assertIn('brand',state.hard_constraint_slots)
        self.assertEqual(len(self.provider.calls),6);self.assertIsNone(CURRENT.get())

    def test_search_exact_native_vnd_and_technical_sellability(self):
        sid=self.searching({'price_range':'0-27000'})
        result=self.call(sid)
        self.assertEqual(result['catalog_version'],self.version)
        self.assertEqual(result['fx_snapshot_id'],self.generation.manifest.fx.id)
        self.assertEqual([p['effective_price_vnd'] for p in result['recommended_products']],[2,26000])
        self.assertTrue(all(p['match_type']=='exact' for p in result['recommended_products']))
        self.assertEqual(result['recommended_products'][1]['price_vnd_estimate'],39000.0) # Legacy source info only.
        reply_request=self.provider.calls[-1]['messages'][-1]['content']
        self.assertIn('"effective_price_vnd": 26000',reply_request)
        self.assertNotIn('39,000',reply_request)
        self.assertEqual(self.call(sid)['recommended_products'],[]) # Already shown exclusion.

    def test_near_price_still_fixed_only_and_native_reason(self):
        sid=self.searching({'price_range':'0-1'})
        result=self.call(sid,modes=('FIXED_VND',))
        self.assertEqual(len(result['recommended_products']),1)
        p=result['recommended_products'][0]
        self.assertEqual(p['effective_price_vnd'],26000);self.assertEqual(p['match_type'],'near')
        self.assertIn('26,000',p['near_reason']);self.assertNotIn('39,000',p['near_reason'])
        self.assertTrue(all(modes==('FIXED_VND',) for _,_,modes in self.query.calls))

    def test_stale_fx_keeps_fixed_even_near(self):
        self.query.now=NOW+timedelta(days=5)
        result=self.call(self.searching({'price_range':'0-1'}))
        self.assertEqual([p['pricing_mode'] for p in result['recommended_products']],['FIXED_VND'])

    def test_target_price_prompt_exact20digits_no26k_conversion(self):
        self.query.price_stats=Mock(return_value=dict(min_vnd=99999999999999999998,max_vnd=99999999999999999999,avg_vnd=Decimal('99999999999999999998.5')))
        manager=SessionManager()
        token=CURRENT.set(ChatBinding(self.generation,manager,('FIXED_VND',),self.provider,'synthetic'))
        try:instruction=source.build_action_instruction(NextAction.ASK_SOFT_SLOT,'price_range',[],{'category':'cốc'})
        finally:CURRENT.reset(token)
        self.assertIn('99,999,999,999,999,999,999',instruction);self.assertNotIn('26,000',instruction)
        self.assertNotIn('tỷ giá tham',instruction)

    def test_unknown_context_or_new_publication_epoch_returns_new_id(self):
        first=self.call();sid=first['session_id']
        restarted=TargetChat(self.registry,source,self.provider)
        self.assertNotEqual(json.loads(restarted.execute(self.request(sid)))['session_id'],sid)
        self.registry.current.return_value=Generation(self.version,2,self.generation.manifest,self.matching,self.query)
        self.assertNotEqual(self.call(sid)['session_id'],sid)

    def test_version_mismatch_precedes_provider_and_context_mutation(self):
        self.registry.current.side_effect=CatalogConflict('CATALOG_VERSION_MISMATCH')
        with self.assertRaises(CatalogConflict):self.call()
        self.assertEqual(self.provider.preflights,0);self.assertEqual(self.target._sessions,{})

    def test_provider_disabled_budget_single_call_left_and_unknown_no_mutation(self):
        for mode in ('disabled','full','unknown'):
            target=TargetChat(self.registry,source,None if mode=='disabled' else self.provider)
            self.provider.claims=19 if mode=='full' else 0;self.provider.unresolved=1 if mode=='unknown' else 0
            with self.assertRaises(ChatUnavailable):target.execute(self.request())
            self.assertEqual(target._sessions,{})
        self.assertEqual(self.provider.calls,[])

    def test_extraction_or_reply_fault_no_retry_context_discarded_safe_error(self):
        for failure,count in [('all',1),('reply',2)]:
            self.provider.calls=[];self.provider.claims=0;self.provider.failure=None
            sid=self.call()['session_id'];before=self.target._sessions[sid][2]
            old=deepcopy(before.to_dict());self.provider.calls=[];self.provider.failure=failure
            with self.assertRaisesRegex(ChatUnavailable,'NO_RETRY'):self.call(sid)
            self.assertEqual(len(self.provider.calls),count)
            self.assertEqual(before.to_dict(),old);self.assertNotIn(sid,self.target._sessions)
            self.assertIsNone(CURRENT.get())

    def test_invalid_extraction_types_and_empty_reply_fail_closed(self):
        for value in ([1],{'category':['invented']},{'hard_constraints':[{}]}):
            self.provider.extraction=value;self.provider.calls=[];self.provider.claims=0
            with self.assertRaises(ChatUnavailable):self.call()
            self.assertEqual(len(self.provider.calls),1);self.assertEqual(self.target._sessions,{})
        self.provider.extraction={};self.provider.reply=''
        with self.assertRaises(ChatUnavailable):self.call()

    def test_late_old_request_keeps_its_original_metadata(self):
        original=self.provider.create
        def switch(**kwargs):
            self.registry.current.return_value=Generation(str(uuid4()),2,self.generation.manifest,self.matching,self.query)
            return original(**kwargs)
        self.provider.chat.completions.create=switch
        self.assertEqual(self.call()['catalog_version'],self.version)

    def test_busy_does_not_start_a_second_turn(self):
        self.target._turn_lock.acquire()
        try:
            with self.assertRaisesRegex(CatalogConflict,'CHAT_BUSY'):self.call()
        finally:self.target._turn_lock.release()
        self.assertEqual(self.provider.calls,[])

    def test_clock_fault_after_binding_resets_context_and_releases_turn(self):
        self.query.store.clock=Mock(side_effect=RuntimeError('private clock detail'))
        with self.assertRaisesRegex(ChatUnavailable,'NO_RETRY'):self.call()
        self.assertIsNone(CURRENT.get());self.assertFalse(self.target._turn_lock.locked())
        self.assertEqual(self.provider.calls,[])

    def test_raw_input_unicode_limits_modes_session_and_extra(self):
        good=dict(message='😀'*2000,catalog_version=self.version,allowed_pricing_modes=['FIXED_VND'])
        self.assertEqual(len(chat_input(wire(good))['message']),2000)
        for change in [dict(message='😀'*2001),dict(message=' '),dict(message=2),dict(message='x\0'),
                       dict(allowed_pricing_modes=[{}]),dict(allowed_pricing_modes=[]),dict(allowed_pricing_modes=['FIXED_VND','FIXED_VND']),
                       dict(session_id=' x'),dict(session_id=''),dict(extra=True),dict(catalog_version='bad')]:
            with self.assertRaises(CatalogInvalid):chat_input(wire({**good,**change}))

    def test_standing_admission_uses_local_budget_only_and_keeps_service_auth(self):
        from fastapi.testclient import TestClient
        from src.development_budget import BudgetBlocked
        app=create_catalog_app(Mock(),'t'*43,worker_enabled=False);mount_chat(app,self.target)
        client=TestClient(app);headers={'Authorization':'Bearer '+'t'*43}
        self.provider.budget=Mock()
        self.assertEqual(client.get('/chat/admission').status_code,401)
        ready=client.get('/chat/admission',headers=headers)
        self.assertEqual(ready.json(),dict(available=True,code='READY'))
        self.provider.budget.admit_turn.side_effect=BudgetBlocked('STANDING_PROVIDER_COOLDOWN')
        stopped=client.get('/chat/admission',headers=headers)
        self.assertEqual(stopped.json(),dict(available=False,code='STANDING_PROVIDER_COOLDOWN'))
        self.assertEqual(self.provider.calls,[]);self.assertEqual(self.provider.preflights,0)
        self.assertEqual(self.target._sessions,{})

    def test_http_auth_and_schema_version_conflict_no_post_retry(self):
        from fastapi.testclient import TestClient
        app=create_catalog_app(Mock(), 't'*43,worker_enabled=False);mount_chat(app,self.target)
        client=TestClient(app);headers={'Authorization':'Bearer '+'t'*43}
        body=dict(message='Cốc demo',catalog_version=self.version,allowed_pricing_modes=['FIXED_VND'])
        self.assertEqual(client.post('/chat',json=body).status_code,401)
        self.assertEqual(client.post('/chat',json={**body,'extra':True},headers=headers).status_code,400)
        self.registry.current.side_effect=CatalogConflict('CATALOG_VERSION_MISMATCH')
        self.assertEqual(client.post('/chat',json=body,headers=headers).status_code,409)
        self.assertEqual(self.provider.calls,[])
        self.registry.current.side_effect=None
        self.target.client=None
        disabled=client.post('/chat',json=body,headers=headers)
        self.assertEqual(disabled.status_code,503)
        self.assertEqual(disabled.json()['error']['code'],'CHAT_PROVIDER_DISABLED')


class DeliveredBaselineRegression(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        before=Path(__file__).resolve().parents[2]/'tmp/a06-before'
        def load(name,path):
            spec=importlib.util.spec_from_file_location(name,path)
            module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
            return module
        cls.old=load('a06_delivered_main',before/'main.py')
        cls.old_extractor=load('a06_delivered_extractor',before/'src/need_extractor.py')

    def test_full_handler_actions_context_prompts_near_and_usd_estimate_unchanged(self):
        extracted=[{'category':'cốc cà phê'}, {'price_range':'0-26000','brand':'Ken Store'},
                   {'color':'đen','hard_constraints':['color']},
                   {'brand':None,'hard_constraints':[]}, {}]
        def replay(module,extractor):
            provider=FakeProvider();manager=SessionManager();records=[];sid=None
            def filtering(slots,hard=None,limit=30):
                # Empty strict budget triggers the actual delivered near flow.
                return [] if slots.get('price_range') else [dict(product_id='B000000001',title='Synthetic cup',price=2.0)]
            def ranking(products,*args,**kwargs):return deepcopy(products[:5])
            with patch.object(module,'session_manager',manager),patch.object(module,'qwen_client',provider),\
                 patch.object(module,'extract_slots',extractor.extract_slots),patch.object(extractor,'_client',provider),\
                 patch.object(module,'rule_based_filter',filtering),patch.object(module,'semantic_rank',ranking),\
                 patch.object(module,'get_price_stats',lambda category:None):
                for number,value in enumerate(extracted):
                    provider.extraction=value
                    result=module.chat(module.ChatRequest(session_id=sid,message='Tin tổng hợp '+str(number)))
                    sid=result.session_id;body=result.model_dump(mode='json');body.pop('session_id')
                    state=deepcopy(manager.get_session(sid).to_dict())
                    for field in ('session_id','created_at','updated_at'):state.pop(field)
                    for field in ('shown_product_ids','asked_slots','hard_constraint_slots'):state[field]=sorted(state[field])
                    records.append((body,state))
            return records,provider.calls
        old,old_calls=replay(self.old,self.old_extractor)
        new,new_calls=replay(source,need_extractor)
        self.assertEqual(old,new);self.assertEqual(old_calls,new_calls)
        self.assertEqual([body['action'] for body,_ in new],['ASK_HARD_SLOT','ASK_SOFT_SLOT','ASK_SOFT_SLOT','SEARCH_PRODUCTS','SEARCH_PRODUCTS'])
        self.assertEqual(new[3][0]['recommended_products'][0]['match_type'],'near')
        self.assertEqual(new[3][0]['recommended_products'][0]['price_vnd_estimate'],52000.0)

    def test_legacy_filter_sql_parameters_unmapped_category_and_size_preserved(self):
        def query(module,category):
            seen=[]
            connection=Mock();connection.__enter__=Mock(return_value=connection);connection.__exit__=Mock(return_value=False)
            connection.execute.side_effect=lambda sql,params:(seen.append((str(sql),params)) or SimpleNamespace(mappings=lambda:SimpleNamespace(all=lambda:[])))
            engine=SimpleNamespace(connect=lambda:connection)
            with patch.object(module,'create_engine',lambda *a,**kw:engine),patch.object(module,'resolve_leaf_categories',lambda value:category),redirect_stdout(io.StringIO()):
                module.rule_based_filter(dict(category='synthetic',price_range='0-26000',color='đen',brand='Ken',product_size_text='20 x 10 cm'),{'color','brand'})
            return seen
        for category in (['Coffee Cups'],[]):self.assertEqual(query(self.old,category),query(source,category))

    def test_legacy_extraction_null_and_hard_flag_parsing_preserved(self):
        for extraction in ({'brand':None,'unknown':None},{'brand':'Ken','hard_constraints':['material','color']},{}):
            values=[]
            for module in (self.old_extractor,need_extractor):
                provider=FakeProvider();provider.extraction=extraction
                with patch.object(module,'_client',provider):values.append(module.extract_slots('Tin tổng hợp',{'brand':'Old'}))
            self.assertEqual(*values)


if __name__=='__main__':unittest.main()
