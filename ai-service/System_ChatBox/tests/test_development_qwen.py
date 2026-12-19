from copy import deepcopy
import json
from pathlib import Path
import sys
import tempfile
import unittest
import io
from contextlib import redirect_stdout

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from src.development_budget import BudgetBlocked
from src.development_qwen import DevelopmentQwen
from test_development_budget import ENDPOINTS


class DevelopmentQwenTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.events = []
        self.posts = []
        self.mode = 'success'
        self.endpoints = deepcopy(ENDPOINTS)
        self.client = DevelopmentQwen('synthetic-local-test-key', Path(self.temp.name) / 'budget.sqlite', transport=httpx.MockTransport(self.handle))
        self.addCleanup(self.client.close)
        self.kwargs = {'model': 'qwen/qwen3.8-27b', 'messages': [{'role': 'user', 'content': 'Synthetic demo'}], 'max_tokens': 500, 'extra_body': {'reasoning': {'enabled': False}}}

    def handle(self, request):
        self.events.append((request.method, request.url.path))
        if request.method == 'GET':
            return httpx.Response(200, json={'data': {'limit': 2, 'limit_remaining': 1.99, 'limit_reset': None} if request.url.path.endswith('/key') else self.endpoints})
        self.posts.append(json.loads(request.content))
        if self.mode == 'timeout': raise httpx.ReadTimeout('synthetic timeout')
        if self.mode == '429': return httpx.Response(429, json={'error': {'message': 'synthetic provider error'}})
        usage = {'prompt_tokens': 100, 'completion_tokens': 5, 'total_tokens': 105, 'cost': 0.00001075}
        if self.mode == 'no_cost': usage.pop('cost')
        if self.mode == 'output_overflow': usage['completion_tokens'] = 501
        return httpx.Response(200, json={'id': 'synthetic-generation', 'object': 'chat.completion', 'created': 1,
            'model': 'qwen/qwen3.8-27b', 'provider': 'wrong' if self.mode == 'wrong_provider' else 'Near AI',
            'choices': [{'index': 0, 'finish_reason': 'stop', 'message': {'role': 'assistant', 'content': 'synthetic'}}], 'usage': usage})

    def test_actual_sdk_serializes_exact_routing_and_updates_shared_ledger(self):
        response = self.client.chat.completions.create(**self.kwargs)
        self.assertEqual(response.choices[0].message.content, 'synthetic')
        self.assertEqual(self.events, [('GET', '/api/v1/key'), ('GET', '/api/v1/models/qwen/qwen3.8-27b/endpoints'), ('POST', '/api/v1/chat/completions')])
        route = self.posts[0]['provider']
        self.assertEqual(route['only'], ['near-ai/fp8'])
        self.assertEqual(route['order'], ['near-ai/fp8'])
        self.assertFalse(route['allow_fallbacks'])
        self.assertTrue(route['require_parameters'])
        self.assertEqual(route['max_price'], {'prompt': 0.04, 'completion': 1.35, 'request': 0, 'image': 0})
        self.assertEqual(self.client.budget.summary()['unresolved'], 0)
        self.assertEqual(self.client.budget.summary()['claims'], 1)

    def test_safe_audit_has_cost_tokens_and_observed_timing_without_prompt_or_key(self):
        self.client.audit_enabled=True
        output=io.StringIO()
        with redirect_stdout(output):self.client.create(**self.kwargs)
        record=json.loads(output.getvalue())['m7_provider_observation']
        self.assertEqual((record['prompt_tokens'],record['completion_tokens'],record['state']),(100,5,'COMPLETED'))
        self.assertGreaterEqual(record['provider_http_decode_ms'],0)
        self.assertNotIn('Synthetic demo',output.getvalue())
        self.assertNotIn('synthetic-local-test-key',output.getvalue())
        self.assertNotIn('messages',record)

    def test_timeout_is_one_post_and_blocks_following_dispatch(self):
        self.mode = 'timeout'
        with self.assertRaises(BudgetBlocked): self.client.create(**self.kwargs)
        with self.assertRaises(BudgetBlocked): self.client.create(**self.kwargs)
        self.assertEqual(len(self.posts), 1)
        self.assertEqual(self.client.budget.summary()['unresolved'], 1)

    def test_429_is_not_retried_by_sdk(self):
        self.mode = '429'
        with self.assertRaises(BudgetBlocked): self.client.create(**self.kwargs)
        self.assertEqual(len(self.posts), 1)
        self.assertEqual(self.client.safe_failures[0]['http_status'],429)
        self.assertEqual(self.client.safe_failures[0]['state'],'UNKNOWN')
        self.assertNotIn('synthetic provider error',json.dumps(self.client.safe_failures))

    def test_missing_cost_blocks_further_requests(self):
        self.mode = 'no_cost'
        with self.assertRaises(BudgetBlocked): self.client.create(**self.kwargs)
        with self.assertRaises(BudgetBlocked): self.client.create(**self.kwargs)
        self.assertEqual(len(self.posts), 1)
        self.assertEqual(self.client.safe_failures[0]['safe_code'],'BUDGET_AMOUNT_MISSING')
        self.assertEqual(self.client.safe_failures[0]['generation_id'],'synthetic-generation')

    def test_provider_identity_and_token_overflow_are_unresolved(self):
        self.mode = 'wrong_provider'
        with self.assertRaises(BudgetBlocked): self.client.create(**self.kwargs)
        self.assertEqual(self.client.budget.summary()['unresolved'], 1)

    def test_output_token_overflow_is_unresolved(self):
        self.mode = 'output_overflow'
        with self.assertRaises(BudgetBlocked): self.client.create(**self.kwargs)
        self.assertEqual(self.client.budget.summary()['unresolved'], 1)

    def test_decimal_cost_keeps_provider_json_precision(self):
        self.client.create(**self.kwargs)
        self.assertEqual(self.client.safe_calls[0]['actual_cost_usd'], '1.075e-05')
        self.assertEqual(self.client.budget.summary()['actual_reported_usd'], '0.00001075')

    def test_changed_endpoint_price_is_rejected_without_post(self):
        self.endpoints['endpoints'][0]['pricing']['prompt'] = '0.0000001'
        with self.assertRaises(BudgetBlocked): self.client.create(**self.kwargs)
        self.assertEqual(len(self.posts), 0)
        self.assertEqual(self.client.budget.summary()['claims'], 0)

    def test_stream_tools_multimodal_and_other_model_cannot_bypass_guard(self):
        changes = [{'stream': True}, {'tools': []}, {'model': 'other'}, {'max_tokens': 601},
                   {'messages': [{'role': 'user', 'content': [{'type': 'image_url'}]}]},
                   {'extra_body': {'provider': {'allow_fallbacks': True}}}]
        for change in changes:
            with self.subTest(change=change), self.assertRaises(BudgetBlocked):
                self.client.create(**dict(self.kwargs, **change))
        self.assertEqual(self.events, [])

    def test_read_only_preflight_never_claims_or_posts(self):
        result = self.client.preflight()
        self.assertEqual(result['whole_context_reserved_usd'], '0.012')
        self.assertEqual(result['batch']['claims'], 0)
        self.assertEqual(len(self.posts), 0)


if __name__ == '__main__': unittest.main()
