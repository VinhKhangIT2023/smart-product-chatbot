from copy import deepcopy
import json
from pathlib import Path
import tempfile
import time
import re
import unittest
import httpx

from aiu04.guard import SyntheticBudget, GuardedTurn, GuardError, CallSpec
from aiu04.provider import FixtureOpenRouterClient,endpoint_bounds,MODEL,ENDPOINT,PROVIDER_NAME


def metadata():
    return dict(id=MODEL,endpoints=[dict(tag=ENDPOINT,model_id=MODEL,status=0,context_length=262144,max_completion_tokens=65536,
        supported_parameters=['max_tokens','temperature','reasoning','response_format'],pricing=dict(prompt='0.00000004',completion='0.00000135',input_cache_read='0.000000018',discount=0))])


class ProviderTests(unittest.TestCase):
    def test_post_can_wait_120_seconds_within_unchanged_turn_deadline(self):
        reads=[]
        def handler(request):
            if request.method=='GET':return httpx.Response(200,json={'data':metadata()})
            reads.append(request.extensions['timeout']['read'])
            return httpx.Response(200,json=dict(model=MODEL,provider=PROVIDER_NAME,choices=[dict(message=dict(content='{}'))],usage=dict(prompt_tokens=100,completion_tokens=100,cost='0.0001')))
        with tempfile.TemporaryDirectory() as directory:
            budget=SyntheticBudget(Path(directory)/'fake.sqlite',create=True,cap='0.1')
            client=FixtureOpenRouterClient(httpx.MockTransport(handler));self.addCleanup(client.close)
            turn=GuardedTurn(budget,client,[CallSpec('verifier',output_tokens=3200,synthetic_bound='0.016')],deadline=time.monotonic()+420,before_dispatch=lambda:None)
            self.assertEqual(turn.call('verifier',[dict(role='user',content='fixture')]),'{}');turn.close()
            self.assertEqual(len(reads),1)
            self.assertGreater(reads[0],119)
            self.assertLessEqual(reads[0],120)

    def test_json_mode_support_is_required_before_dispatch(self):
        data=metadata();data['endpoints'][0]['supported_parameters'].remove('response_format')
        with self.assertRaisesRegex(GuardError,'ENDPOINT_CAPABILITY_CHANGED'):endpoint_bounds(data)

    def test_web_consumer_and_provider_use_same_closed_endpoint(self):
        consumer=Path(__file__).resolve().parents[3]/'web-platform/src/main/java/thesis/webplatform/chat/ai/AiChatV2Codec.java'
        source=consumer.read_text(encoding='utf-8')
        selected=re.search(r'call\.path\("endpoint"\).*?\.equals\("([^"]+)"\)',source)
        self.assertIsNotNone(selected,'Closed consumer endpoint must be explicitly bound')
        self.assertEqual(selected[1],ENDPOINT,'Provider switch must update the Java consumer before live traffic')

    def test_selected_provider_identity_is_still_required(self):
        def handler(request):
            if request.method=='GET':return httpx.Response(200,json={'data':metadata()})
            return httpx.Response(200,json=dict(model=MODEL,provider='UNAPPROVED_PROVIDER',choices=[dict(message=dict(content='{}'))],usage=dict(prompt_tokens=10,completion_tokens=1,cost='0')))
        client=FixtureOpenRouterClient(httpx.MockTransport(handler));self.addCleanup(client.close)
        prepared=client.prepare('extraction',timeout=10)
        with self.assertRaisesRegex(GuardError,'PROVIDER_IDENTITY_INVALID'):
            client.dispatch('extraction',[dict(role='user',content='fixture')],output_tokens=1800,timeout=10,prepared=prepared)

    def test_exact_metadata_bounds_and_unbounded_fields_fail_closed(self):
        self.assertEqual({k:str(v) for k,v in endpoint_bounds(metadata()).items()},dict(extraction='0.014',verifier='0.016'))
        for field,value in [('tag','other'),('context_length',1000000),('status',-2),('max_completion_tokens',600)]:
            data=metadata();data['endpoints'][0][field]=value
            with self.subTest(field=field),self.assertRaises(GuardError):endpoint_bounds(data)
        for key,value in [('request','0.01'),('prompt','0.00000005'),('completion','NaN')]:
            data=metadata();data['endpoints'][0]['pricing'][key]=value
            with self.subTest(key=key),self.assertRaises(GuardError):endpoint_bounds(data)

    def test_real_transport_is_never_accepted(self):
        with self.assertRaisesRegex(GuardError,'PAID_SMOKE_NOT_APPROVED'):FixtureOpenRouterClient(None)

    def test_guarded_mock_http_uses_exact_routes_bound_and_no_fallback(self):
        requests=[]
        def handler(request):
            requests.append(request)
            if request.method=='GET':return httpx.Response(200,json={'data':metadata()})
            body=json.loads(request.content)
            self.assertEqual(body['model'],MODEL);self.assertEqual(body['max_tokens'],1800)
            self.assertEqual(body['provider']['only'],[ENDPOINT]);self.assertFalse(body['provider']['allow_fallbacks'])
            self.assertEqual(body['reasoning'],{'enabled':False})
            self.assertEqual(body['response_format'],{'type':'json_object'})
            return httpx.Response(200,json=dict(model=MODEL,provider=PROVIDER_NAME,choices=[dict(message=dict(content='{}'))],usage=dict(prompt_tokens=100,completion_tokens=100,cost='0.0001')))
        with tempfile.TemporaryDirectory() as directory:
            budget=SyntheticBudget(Path(directory)/'fake.sqlite',create=True,cap='0.1')
            client=FixtureOpenRouterClient(httpx.MockTransport(handler));self.addCleanup(client.close)
            turn=GuardedTurn(budget,client,[CallSpec('extraction',output_tokens=1800,synthetic_bound='0.014')],deadline=time.monotonic()+95,before_dispatch=lambda:None)
            self.assertEqual(turn.call('extraction',[dict(role='user',content='fixture')]),'{}');turn.close()
            self.assertEqual([r.method for r in requests],['GET','POST']);self.assertEqual(budget.summary()['states'],['COMPLETED'])

    def test_metadata_failure_is_before_dispatch_and_releases_reservation(self):
        requests=[]
        def handler(request):requests.append(request.method);return httpx.Response(503)
        with tempfile.TemporaryDirectory() as directory:
            budget=SyntheticBudget(Path(directory)/'fake.sqlite',create=True,cap='0.1')
            client=FixtureOpenRouterClient(httpx.MockTransport(handler));self.addCleanup(client.close)
            turn=GuardedTurn(budget,client,[CallSpec('extraction',output_tokens=1800,synthetic_bound='0.014')],deadline=time.monotonic()+95,before_dispatch=lambda:None)
            with self.assertRaisesRegex(GuardError,'METADATA_UNAVAILABLE'):turn.call('extraction',[dict(role='user',content='fixture')])
            turn.close();self.assertEqual(requests,['GET']);self.assertEqual(turn.dispatched,0)
            self.assertEqual(budget.summary()['states'],['RELEASED'])

    def test_provider_503_has_one_post_and_retains_unknown(self):
        requests=[]
        def handler(request):
            requests.append(request.method)
            return httpx.Response(200,json={'data':metadata()}) if request.method=='GET' else httpx.Response(503)
        with tempfile.TemporaryDirectory() as directory:
            budget=SyntheticBudget(Path(directory)/'fake.sqlite',create=True,cap='0.1')
            client=FixtureOpenRouterClient(httpx.MockTransport(handler));self.addCleanup(client.close)
            turn=GuardedTurn(budget,client,[CallSpec('extraction',output_tokens=1800,synthetic_bound='0.014')],deadline=time.monotonic()+95,before_dispatch=lambda:None)
            with self.assertRaisesRegex(GuardError,'^PROVIDER_DISPATCH_UNRESOLVED_HTTP_503$'):turn.call('extraction',[dict(role='user',content='fixture')])
            turn.close();self.assertTrue(turn.unresolved);self.assertEqual(requests,['GET','POST'])
            self.assertEqual(budget.summary()['states'],['UNKNOWN'])

    def test_http_status_diagnostic_does_not_retain_body_or_retry(self):
        requests=[]
        def handler(request):
            requests.append(request.method)
            return httpx.Response(429,text='PRIVATE_PROVIDER_BODY_SENTINEL',headers={'x-private':'PRIVATE_HEADER_SENTINEL'})
        client=FixtureOpenRouterClient(httpx.MockTransport(handler));self.addCleanup(client.close)
        with self.assertRaisesRegex(GuardError,'^PROVIDER_RATE_LIMITED$') as raised:
            client._request('POST','/chat/completions',deadline=time.monotonic()+10,body={})
        self.assertEqual(requests,['POST'])
        self.assertNotIn('PRIVATE',str(raised.exception))
