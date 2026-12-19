from dataclasses import replace
from datetime import timedelta
import json
from pathlib import Path
import tempfile
import unittest

import test_aiu03_query as fixture
from aiu03.fixtures import ADMIN
from aiu04.context import Binding, ContextStore, ContextError
from aiu04.engine import Engine
from aiu04.guard import FakeReply, ScriptedClient, SyntheticBudget
from aiu04.protocol import encode_result, extracted_update
from aiu04.verifier import ParseError
from aiu04.retrieval import RerankerSeam, RetrievalError


class Ranker:
    identity={'fixture':'SYNTHETIC_RANKER_NOT_ARTIFACT_PROOF'}
    def __init__(self,q):self.q=q;self.calls=0
    def __call__(self,rows,modes,text,**kw):
        self.calls+=1
        return self.q.details([p['product_id'] for p in rows],modes)[:kw['top_k']]


def audit(rows,status='exact',**kw):
    items=[dict(product_id=p['product_id'],status=status,reason='Có dữ kiện catalog',evidence=[dict(field='title',quote=p['title'])],missing=[]) for p in rows]
    return FakeReply(json.dumps(dict(items=items,question=None)|kw,ensure_ascii=False))


class EngineTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.owner=fixture.QueryTests();self.q=self.owner.view()
        self.store=ContextStore(Path(self.temp.name)/'context.sqlite',create=True)
        self.budget=SyntheticBudget(Path(self.temp.name)/'synthetic.sqlite',create=True,cap='0.1')
        self.binding=Binding('opaque-owner-fixture',1,'aiu04-fixture','cpu-no-bge',self.q.version,6)
        self.live=True;self.client=ScriptedClient([]);self.ranker=Ranker(self.q)
        self.engine=Engine(store=self.store,query=self.q,ranker=self.ranker,budget=self.budget,client=self.client,binding=self.binding,catalog_fence=lambda b:self.live)
        self.sid=self.engine.new_session();self.counter=0

    def run_turn(self,message,replies):
        self.client.replies.extend(replies);self.counter+=1
        return self.engine.execute(self.sid,str(self.counter),message,['FIXED_VND'])

    def search(self):
        return self.run_turn('cần mug',[FakeReply('{"category":"mug"}'),audit(self.q.details([ADMIN],['FIXED_VND']))])

    def test_search_full_seam_uses_catalog_vnd_and_provenance(self):
        result=self.search()
        self.assertEqual(result['outcome'],'SUCCESS');self.assertIn('25,000 VND',result['reply'])
        self.assertEqual(result['recommended_products'][0]['effective_price_vnd'],25000)
        self.assertEqual(result['trace']['verifier_status'],'COMPLETE')
        self.assertEqual([c['phase'] for c in self.client.calls],['extraction','verifier'])
        self.assertNotIn('price',result['recommended_products'][0]);self.assertNotIn('opaque-owner-fixture',encode_result(result).decode())

    def test_more_exhausted_is_scoped_and_skips_extraction_and_provider(self):
        self.search();result=self.run_turn('xem thêm',[])
        self.assertEqual(result['action'],'CATALOG_EXHAUSTED');self.assertIn('SCOPED_EXHAUSTED',result['warnings'])
        self.assertEqual(len(self.client.calls),2)

    def test_detail_ordinal_and_missing_reference_use_no_provider(self):
        self.search();result=self.run_turn('chi tiết mẫu 1',[])
        self.assertEqual(result['action'],'PRODUCT_DETAILS');self.assertIn('25,000 VND',result['reply'])
        self.assertEqual(self.run_turn('chi tiết mẫu 9',[])['action'],'CLARIFY_PRODUCT')
        self.assertEqual(len(self.client.calls),2)

    def test_new_budget_with_reference_is_new_requirement_not_details(self):
        self.search();result=self.run_turn('mẫu 1 giá dưới 100k',[FakeReply('{"price_range":"0-100000"}'),audit(self.q.details([ADMIN],['FIXED_VND']))])
        self.assertEqual(result['action'],'SEARCH_PRODUCTS');self.assertEqual(result['slots']['price_range'],'0-100000')

    def test_end_skips_all_provider_calls(self):
        result=self.run_turn('cảm ơn',[])
        self.assertEqual(result['action'],'END_SESSION');self.assertFalse(self.client.calls)

    def test_clarify_category_and_ambiguous_material_do_not_call_audit(self):
        result=self.run_turn('xin chào',[FakeReply('{}')])
        self.assertEqual(result['action'],'ASK_HARD_SLOT')
        result=self.run_turn('mug chất liệu kỳ lạ',[FakeReply('{"category":"mug","material":"unknown material","hard_constraints":["material"]}')])
        self.assertEqual(result['action'],'CLARIFY_MATERIAL')
        self.assertEqual([c['phase'] for c in self.client.calls],['extraction','extraction'])

    def test_global_is_audited_and_not_claimed_from_taxonomy(self):
        result=self.run_turn('loại chưa có tên',[FakeReply('{"category":"unknown","retrieval_query":"coffee mug"}'),audit(self.q.details([ADMIN],['FIXED_VND']))])
        self.assertEqual(result['outcome'],'SUCCESS');self.assertIn('GLOBAL_TYPE_AUDIT',result['warnings'])

    def test_no_candidates_and_no_verified_match_are_distinct(self):
        result=self.run_turn('mug hãng Other',[FakeReply('{"category":"mug","brand":"Other","hard_constraints":["brand"]}')])
        self.assertEqual(result['outcome'],'SUCCESS');self.assertEqual(result['trace']['verifier_status'],'NOT_RUN')
        result=self.run_turn('bỏ hãng',[FakeReply('{"clear_slots":["brand"]}'),audit(self.q.details([ADMIN],['FIXED_VND']),status='uncertain')])
        self.assertEqual(result['outcome'],'SUCCESS');self.assertIn('NO_VERIFIED_MATCH',result['warnings'])
        self.assertFalse(self.store.load(self.sid,self.binding)[0]['shown'])

    def test_verifier_malformed_is_failed_and_does_not_commit_needs_or_shown(self):
        result=self.run_turn('cần mug',[FakeReply('{"category":"mug"}'),FakeReply('{broken')])
        self.assertEqual(result['outcome'],'FAILED');self.assertEqual(result['action'],'RETRY')
        state,rev=self.store.load(self.sid,self.binding)
        self.assertEqual(rev,0);self.assertIsNone(state['slots']['category']);self.assertEqual(state['shown'],[])
        self.assertEqual(self.budget.summary()['states'],['COMPLETED','COMPLETED'])

    def test_timeout_after_dispatch_unknown_does_not_repeat(self):
        result=self.run_turn('cần mug',[TimeoutError()])
        self.assertEqual(result['outcome'],'UNKNOWN')
        with self.assertRaisesRegex(ContextError,'TURN_ALREADY_UNKNOWN'):self.engine.execute(self.sid,'1','cần mug',['FIXED_VND'])
        self.assertEqual(len(self.client.calls),1)

    def test_budget_block_before_dispatch_is_rejected(self):
        _,ids=self.budget.reserve([__import__('aiu04.guard',fromlist=['CallSpec']).CallSpec('extraction',synthetic_bound='0.1')])
        result=self.run_turn('cần mug',[])
        self.assertEqual(result['outcome'],'REJECTED');self.assertFalse(self.client.calls)

    def test_extractor_invalid_json_unknown_slots_and_bad_types_preserve_state(self):
        for raw in ('{}junk','{"category":3}','{"unknown":"mug"}','{"requirements":[{"aspect":"brand"}]}','{"category":"mug","category":"chair"}'):
            with self.subTest(raw=raw):
                result=self.run_turn('cần mug',[FakeReply(raw)])
                self.assertEqual(result['outcome'],'FAILED');self.assertEqual(self.store.load(self.sid,self.binding)[1],0)

    def test_publication_change_after_provider_does_not_commit(self):
        original=self.client.dispatch
        def dispatch(*a,**kw):
            response=original(*a,**kw);self.live=False;return response
        self.client.dispatch=dispatch
        result=self.run_turn('cần mug',[FakeReply('{"category":"mug"}')])
        self.assertEqual(result['outcome'],'FAILED');self.assertEqual(self.store.load(self.sid,self.binding)[1],0)

    def test_ranker_cannot_supply_invented_price_or_unknown_id(self):
        def forged(rows,*args,**kw):return [dict(rows[0],effective_price_vnd=1,title='Invented title')]
        forged.identity={'fixture':'FORGED_RANKER'};self.engine.ranker=forged
        result=self.search()
        self.assertEqual(result['recommended_products'][0]['effective_price_vnd'],25000)
        self.assertNotIn('Invented title',result['reply'])
        def unknown(*a,**kw):return [{'product_id':'unknown'}]
        unknown.identity={'fixture':'UNKNOWN_RANKER'};self.engine.ranker=unknown
        result=self.run_turn('đổi ngân sách dưới 200k',[FakeReply('{"price_range":"0-200000"}')])
        self.assertEqual(result['outcome'],'FAILED');self.assertFalse(result['recommended_products'])

    def test_near_budget_has_explicit_reason_and_never_relaxes_negation(self):
        result=self.run_turn('mug dưới 1k',[FakeReply('{"category":"mug","price_range":"0-1000"}'),audit(self.q.details([ADMIN],['FIXED_VND']))])
        self.assertEqual(result['recommended_products'][0]['match_type'],'near');self.assertIn('NEAR_MATCH',result['warnings'])
        details=self.run_turn('chi tiết mẫu 1',[])
        self.assertEqual(details['recommended_products'][0]['match_type'],'near')
        result=self.run_turn('không hãng Maker',[FakeReply('{"excluded_brands":["Maker"]}')])
        self.assertFalse(result['recommended_products'])

    def test_null_unmentioned_lists_do_not_fail_or_clear_prior_needs(self):
        result=self.run_turn('cần mug',[FakeReply('{"category":"mug","requirements":null,"clear_slots":null}'),audit(self.q.details([ADMIN],['FIXED_VND']))])
        self.assertEqual(result['outcome'],'SUCCESS');self.assertEqual(result['slots']['category'],'mug')

    def test_fx_expiry_between_verifier_and_commit_rejects_usd_cards(self):
        usd=fixture.row('BTESTUSD');usd.update(source='DATASET1',source_price_usd='1.5',pricing_mode='USD_DERIVED')
        usd['attributes'].update(price='1.5',currency='USD')
        q=self.owner.view([usd]);self.q=q;self.ranker.q=q;self.engine.query=q
        self.binding=replace(self.binding,generation=q.version);self.engine.binding=self.binding;self.sid=self.engine.new_session()
        self.client.replies=[FakeReply('{"category":"mug"}'),audit(q.details(['BTESTUSD'],['USD_DERIVED']))]
        original=self.client.dispatch
        def expiry(phase,*args,**kw):
            reply=original(phase,*args,**kw)
            if phase=='verifier':self.owner.store.now+=timedelta(hours=72)
            return reply
        self.client.dispatch=expiry
        result=self.engine.execute(self.sid,'fx-expiry','cần mug',['USD_DERIVED'])
        self.assertEqual(result['outcome'],'FAILED');self.assertEqual(result['error_code'],'CATALOG_ELIGIBILITY_CHANGED')
        self.assertEqual(self.store.load(self.sid,self.binding)[1],0)

    def test_partial_audit_only_accepts_valid_evidence(self):
        other='9b5ea270-a17a-4c74-9abe-53fe804385b5'
        extra=fixture.row(other,title='Second mug')
        q=self.owner.view([fixture.row(),extra]);self.q=q;self.ranker.q=q;self.engine.query=q
        self.binding=replace(self.binding,generation=q.version);self.engine.binding=self.binding;self.sid=self.engine.new_session()
        rows=q.details([ADMIN,other],['FIXED_VND'])
        valid=json.loads(audit(rows).content);valid['items'][1]['evidence'][0]['quote']='fabricated'
        result=self.run_turn('cần mug',[FakeReply('{"category":"mug"}'),FakeReply(json.dumps(valid))])
        self.assertEqual(result['outcome'],'SUCCESS');self.assertIn('PARTIAL_VERIFICATION',result['warnings'])
        self.assertEqual([p['product_id'] for p in result['recommended_products']],[ADMIN])

    def test_missing_critical_evidence_cannot_pass_as_exact(self):
        data=json.loads(audit(self.q.details([ADMIN],['FIXED_VND'])).content)
        data['items'][0]['missing']=['compatibility evidence']
        result=self.run_turn('cần mug',[FakeReply('{"category":"mug"}'),FakeReply(json.dumps(data))])
        self.assertFalse(result['recommended_products']);self.assertEqual(result['trace']['evidence'][0]['status'],'uncertain')

    def test_protocol_rejects_raw_trace_unknown_version_and_bad_card_money(self):
        result=self.search()
        result['trace']['prompt']='secret'
        with self.assertRaisesRegex(ParseError,'TRACE_ALLOWLIST'):encode_result(result)
        result['trace'].pop('prompt');result['protocol_version']=3
        with self.assertRaises(ParseError):encode_result(result)
        result['protocol_version']=2;result['recommended_products'][0]['effective_price_vnd']=1.0
        with self.assertRaises(ParseError):encode_result(result)


class RerankerTests(unittest.TestCase):
    def test_offline_seam_readiness_deadline_shape_and_stable_order(self):
        class Worker:
            is_ready=True;values=[.1,.8]
            def ready(self):return self.is_ready
            def score(self,q,rows,timeout):self.timeout=timeout;return self.values
        worker=Worker();seam=RerankerSeam(worker,clock=lambda:10)
        rows=[{'product_id':'a'},{'product_id':'b'}]
        self.assertEqual(seam.rank(rows,'query',deadline=20)[0]['product_id'],'b');self.assertEqual(worker.timeout,10)
        worker.is_ready=False
        with self.assertRaisesRegex(RetrievalError,'NOT_READY'):seam.rank(rows,'query',deadline=20)
        worker.is_ready=True
        with self.assertRaisesRegex(RetrievalError,'DEADLINE'):seam.rank(rows,'query',deadline=9)
        worker.values=[float('nan'),1]
        with self.assertRaisesRegex(RetrievalError,'RESULT_INVALID'):seam.rank(rows,'query',deadline=20)


if __name__=='__main__':unittest.main()
