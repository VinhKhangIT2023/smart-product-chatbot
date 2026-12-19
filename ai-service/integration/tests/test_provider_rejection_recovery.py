from datetime import datetime,timedelta,timezone
from decimal import Decimal
from pathlib import Path
import json,tempfile,time,unittest
import httpx
from aiu04.guard import ProviderRejected,GuardError,FakeReply,CallSpec
from aiu04.provider import FixtureOpenRouterClient
from aiu04.provider import refusal_diagnostic
from aiu04.shared_accounting import create_fixture
from aiu04.context import ContextError
from aiu04.vendor.money import explicit_budget
import test_aiu04_engine as fixture
from test_aiu04_engine import audit
from aiu03.fixtures import ADMIN


class HttpRefusalTests(unittest.TestCase):
    def test_diagnostic_never_retains_raw_error_or_user_metadata(self):
        value=refusal_diagnostic({'user_id':'PRIVATE_SENTINEL','error':{'message':'PRIVATE_SENTINEL rate limited',
            'metadata':{'raw':'PRIVATE_RAW tokens','provider_name':'Near AI','limit_source':'PRIVATE_LIMIT'}}})
        self.assertNotIn('PRIVATE',json.dumps(value))
        self.assertTrue(value['terms']['rate']);self.assertTrue(value['terms']['tokens'])
        self.assertEqual(value['limit_source'],'UNSPECIFIED')
    def request(self,status,payload,headers=None):
        requests=[]
        def handler(request):requests.append(request);return httpx.Response(status,json=payload,headers=headers)
        client=FixtureOpenRouterClient(httpx.MockTransport(handler));self.addCleanup(client.close)
        try:return client._request('POST','/chat/completions',deadline=time.monotonic()+10,body={})
        finally:self.assertEqual(len(requests),1)

    def test_confirmed_refusal_sanitizes_and_observes_retry_after(self):
        with self.assertRaises(ProviderRejected) as caught:
            self.request(429,{'error':{'code':429,'message':'PRIVATE_PROVIDER_TEXT'}},{'Retry-After':'120'})
        self.assertEqual(str(caught.exception),'PROVIDER_RATE_LIMITED')
        self.assertEqual(caught.exception.retry_after_seconds,120)
        self.assertEqual(len(caught.exception.response_sha256),64)
        self.assertNotIn('PRIVATE',repr(vars(caught.exception)))

    def test_ambiguous_and_partial_results_do_not_become_safe_refusals(self):
        for status,body in ((503,{'error':{'code':503}}),(429,{'error':{'code':429},'usage':{}}),
                            (429,{'error':{'code':429},'id':'partial'}),(429,{'error':{'code':500}})):
            with self.subTest(status=status,body=body),self.assertRaises(GuardError) as caught:self.request(status,body)
            self.assertNotIsInstance(caught.exception,ProviderRejected)

    def test_gateway_refusal_can_include_extra_envelope_metadata(self):
        with self.assertRaises(ProviderRejected):self.request(429,{'error':{'code':429},'user_id':'PRIVATE_SENTINEL'})


class RecoveryEngineTests(unittest.TestCase):
    setUp=fixture.EngineTests.setUp
    run_turn=fixture.EngineTests.run_turn
    search=fixture.EngineTests.search

    def test_original_customer_range_is_valid_without_a_model(self):
        for message in ('300 tới 600k','giá từ 300 tới 600k','từ 300k đến 600k'):
            self.assertEqual(explicit_budget(message),'300000-600000')

    def test_verifier_refusal_does_not_commit_partial_new_criteria(self):
        self.search();before=self.store.load(self.sid,self.binding)
        failed=self.run_turn('Tôi ưu tiên màu trắng',[FakeReply('{"color":"trắng"}'),ProviderRejected('a'*64,90)])
        self.assertEqual(failed['outcome'],'FAILED')
        self.assertEqual(failed['trace']['dispatches'],2)
        self.assertEqual(self.store.load(self.sid,self.binding),before)
        self.assertIsNone(failed['slots']['color'])

    def test_refusal_keeps_committed_needs_and_allows_explicit_new_turn(self):
        first=self.search();before,revision=self.store.load(self.sid,self.binding)
        failed=self.run_turn('300 tới 600k',[ProviderRejected('a'*64,60)])
        self.assertEqual(failed['outcome'],'FAILED');self.assertEqual(failed['error_code'],'PROVIDER_RATE_LIMITED')
        self.assertEqual(self.store.load(self.sid,self.binding),(before,revision))
        calls=len(self.client.calls)
        with self.assertRaisesRegex(ContextError,'TURN_ALREADY_FAILED'):
            self.engine.execute(self.sid,'2','300 tới 600k',['FIXED_VND'])
        self.assertEqual(len(self.client.calls),calls)
        result=self.run_turn('300 tới 600k',[FakeReply('{"price_range":"300000-600000"}'),audit(self.q.details([ADMIN],['FIXED_VND']))])
        self.assertEqual(result['outcome'],'SUCCESS',result)
        self.assertEqual(result['slots']['price_range'],'300000-600000')
        self.assertEqual(result['slots']['category'],first['slots']['category'])
        self.assertEqual(self.store.load(self.sid,self.binding)[1],revision+1)

    def test_unconfirmed_transport_error_still_fences_context(self):
        self.search();failed=self.run_turn('300 tới 600k',[GuardError('PROVIDER_DISPATCH_UNRESOLVED_HTTP_429')])
        self.assertEqual(failed['outcome'],'UNKNOWN')
        with self.assertRaisesRegex(ContextError,'CONTEXT_BUSY_OR_UNKNOWN'):
            self.engine.execute(self.sid,'3','300 tới 600k',['FIXED_VND'])


class RejectionAccountingTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.now=datetime(2026,11,21,tzinfo=timezone.utc)
        self.ledger=create_fixture(Path(self.temp.name)/'fixture.sqlite',lambda:self.now)

    def rejected(self):
        branch,ids=self.ledger.reserve([CallSpec('extraction',synthetic_bound='0.014')],key_remaining='1')
        self.ledger.dispatch(ids['extraction'])
        self.ledger.rejected(ids['extraction'],ProviderRejected('b'*64,120))
        self.ledger.release(branch)
        return ids['extraction']

    def test_full_charge_actual_null_cooldown_and_no_quota_increase_across_day(self):
        rid=self.rejected();summary=self.ledger.summary()
        self.assertEqual(summary['unresolved'],0)
        self.assertEqual(Decimal(summary['unverified_key_liability_usd']),Decimal('.014'))
        self.assertEqual(summary['actual_reported_usd'],'0')
        self.assertTrue(summary['paused'])
        before=Decimal(summary['available_usd'])
        with self.ledger.legacy._connect() as db:
            self.assertEqual(db.execute('SELECT state,actual_cost_usd FROM calls').fetchone(),('UNKNOWN',None))
        self.now+=timedelta(seconds=121)
        self.assertFalse(self.ledger.summary()['paused'])
        self.now+=timedelta(days=1)
        summary=self.ledger.summary()
        self.assertLessEqual(Decimal(summary['available_usd']),before)
        self.assertEqual(Decimal(summary['unverified_key_liability_usd']),Decimal('.014'))
        self.assertFalse(self.ledger.unresolved(rid))

    def test_tampered_or_missing_observation_fails_closed(self):
        self.rejected()
        with self.ledger.legacy._connect() as db:db.execute("UPDATE standing_calls SET observation_json=NULL")
        self.assertEqual(self.ledger.summary()['unresolved'],1)

    def test_safe_diagnostic_is_persisted_but_raw_diagnostic_is_rejected(self):
        branch,ids=self.ledger.reserve([CallSpec('extraction',synthetic_bound='0.014')],key_remaining='1')
        self.ledger.dispatch(ids['extraction'])
        error=ProviderRejected('c'*64,60);error.safe_diagnostic={'raw':'PRIVATE_SENTINEL'}
        with self.assertRaisesRegex(RuntimeError,'DIAGNOSTIC_INVALID'):self.ledger.rejected(ids['extraction'],error)
        error.safe_diagnostic=refusal_diagnostic({'error':{'message':'PRIVATE_SENTINEL rate limited'}})
        self.ledger.rejected(ids['extraction'],error)
        with self.ledger.legacy._connect() as db:stored=db.execute('SELECT observation_json FROM standing_calls').fetchone()[0]
        self.assertNotIn('PRIVATE',stored);self.assertTrue(json.loads(stored)['diagnostic']['terms']['rate'])

    def test_unrelated_unknown_still_requires_review(self):
        self.rejected()
        with self.ledger.legacy._connect() as db:
            db.execute("INSERT INTO calls VALUES('other','UNKNOWN','0.016',NULL)")
            db.execute("INSERT INTO standing_calls VALUES('other','CONTINUOUS-B-2026-10-17',?, '2026-11-21',NULL)",(self.now.isoformat(),))
        summary=self.ledger.summary()
        self.assertEqual(summary['unresolved'],1)
        self.assertEqual(Decimal(summary['unresolved_reserved_usd']),Decimal('.016'))
