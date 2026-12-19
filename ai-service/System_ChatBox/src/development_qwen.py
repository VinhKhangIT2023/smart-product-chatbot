"""Explicit development-only OpenRouter adapter; shared durable batch guard.

Both baseline Qwen callers can share this adapter. No normal runtime is enabled
by importing it. Errors expose safe codes; raw provider payloads stay in memory.
"""
import json
import re
from datetime import datetime, timezone
import time
from types import SimpleNamespace

import httpx
from openai import OpenAI

from src.development_budget import (BudgetBlocked, DevelopmentBudget, MODEL,
                                    ENDPOINT, OUTPUT_CEILING, CONTEXT_CEILING,
                                    PROMPT_PRICE_CEILING, COMPLETION_PRICE_CEILING)

BASE = 'https://openrouter.ai/api/v1'


class DevelopmentQwen:
    def __init__(self, key, ledger_path, *, transport=None, grant_id=None, audit_enabled=False, budget=None):
        self.budget = budget if budget is not None else DevelopmentBudget(ledger_path, grant_id=grant_id)
        self.http = httpx.Client(verify=True, trust_env=False, follow_redirects=False,
                                 timeout=httpx.Timeout(90, connect=3), transport=transport)
        self.sdk = OpenAI(api_key=key, base_url=BASE, max_retries=0,
                          http_client=self.http, timeout=httpx.Timeout(90, connect=3))
        self.chat = SimpleNamespace(completions=SimpleNamespace(create=self.create))
        self.safe_calls = []
        self.safe_failures = []
        self.audit_enabled = audit_enabled

    def _metadata(self, path):
        try:
            # Explicit auth is reused from the SDK without logging credentials.
            response = self.http.get(BASE + path, headers=self.sdk.auth_headers, timeout=30)
            if response.status_code != 200 or len(response.content) > 1024 * 1024:
                raise BudgetBlocked('PROVIDER_PREFLIGHT_FAILED')
            data = json.loads(response.content, parse_float=str)['data']
            if not isinstance(data, dict):
                raise BudgetBlocked('PROVIDER_METADATA_INVALID')
            return data
        except BudgetBlocked:
            raise
        except Exception:
            raise BudgetBlocked('PROVIDER_PREFLIGHT_FAILED') from None

    def preflight(self):
        from src.development_budget import bounded_endpoint_cost, bounded_key_remaining
        metadata = self._metadata('/key')
        endpoints = self._metadata('/models/qwen/qwen3.8-27b/endpoints')
        upper = bounded_endpoint_cost(endpoints)
        remaining = bounded_key_remaining(metadata)
        if remaining < upper:
            raise BudgetBlocked('KEY_QUOTA_NOT_READY')
        return {'model': MODEL, 'endpoint': ENDPOINT, 'whole_context_reserved_usd': str(upper),
                'key_limit_usd': str(metadata.get('limit')), 'key_remaining_usd': str(remaining),
                'inference': 'NOT_RUN', 'batch': self.budget.summary()}

    def create(self, **kwargs):
        allowed = {'model', 'messages', 'max_tokens', 'temperature', 'extra_headers', 'extra_body'}
        if set(kwargs) - allowed or kwargs.get('model') != MODEL:
            raise BudgetBlocked('DEVELOPMENT_REQUEST_NOT_ALLOWED')
        output = kwargs.get('max_tokens')
        messages = kwargs.get('messages')
        if type(output) is not int or not 1 <= output <= OUTPUT_CEILING or not isinstance(messages, list) or not messages:
            raise BudgetBlocked('DEVELOPMENT_REQUEST_NOT_ALLOWED')
        for message in messages:
            if not isinstance(message, dict) or set(message) != {'role', 'content'} or message['role'] not in {'system', 'user', 'assistant'} or not isinstance(message['content'], str):
                raise BudgetBlocked('TEXT_ONLY_REQUEST_REQUIRED')
        if len(json.dumps(messages, ensure_ascii=False).encode('utf-8')) > 64 * 1024:
            raise BudgetBlocked('DEVELOPMENT_PROMPT_TOO_LARGE')
        if kwargs.get('extra_body', {'reasoning': {'enabled': False}}) != {'reasoning': {'enabled': False}}:
            raise BudgetBlocked('DEVELOPMENT_EXTRA_BODY_NOT_ALLOWED')
        if set(kwargs.get('extra_headers', {})) - {'HTTP-Referer', 'X-Title'}:
            raise BudgetBlocked('DEVELOPMENT_HEADERS_NOT_ALLOWED')
        metadata = self._metadata('/key')
        endpoints = self._metadata('/models/qwen/qwen3.8-27b/endpoints')
        claim = self.budget.reserve(metadata, endpoints)
        generation_id=None
        sent_at=datetime.now(timezone.utc).isoformat();began=time.perf_counter()
        try:
            # Only this exact endpoint: no account-wide or model fallback, retry,
            # plugin, tool, multimodal or cache-write request can expand billing.
            kwargs['extra_body'] = {'reasoning': {'enabled': False}, 'provider': {
                'only': [ENDPOINT], 'order': [ENDPOINT], 'allow_fallbacks': False,
                'require_parameters': True, 'data_collection': 'deny',
                'max_price': {'prompt': float(PROMPT_PRICE_CEILING * 1000000),
                              'completion': float(COMPLETION_PRICE_CEILING * 1000000),
                              'request': 0, 'image': 0}}}
            raw = self.sdk.chat.completions.with_raw_response.create(**kwargs)
            if len(raw.content) > 1024 * 1024:
                raise BudgetBlocked('PROVIDER_RESPONSE_TOO_LARGE')
            response = raw.parse()
            if isinstance(response.id,str) and re.fullmatch('[A-Za-z0-9_-]{1,128}',response.id):
                generation_id=response.id
            usage = response.usage
            if response.model != MODEL or getattr(response, 'provider', None) != 'Near AI' or usage is None:
                raise BudgetBlocked('PROVIDER_RESPONSE_IDENTITY_INVALID')
            if type(usage.prompt_tokens) is not int or not 0 <= usage.prompt_tokens <= CONTEXT_CEILING or type(usage.completion_tokens) is not int or not 0 <= usage.completion_tokens <= output:
                raise BudgetBlocked('PROVIDER_USAGE_EXCEEDS_BOUND')
            # Preserve the provider's decimal JSON spelling for billing; SDK
            # extra fields otherwise pass through binary floats.
            cost = json.loads(raw.content, parse_float=str).get('usage', {}).get('cost')
            self.budget.complete(claim, cost)
            self.safe_calls.append({'claim_id': claim, 'model': response.model, 'endpoint': ENDPOINT,
                                    'prompt_tokens': usage.prompt_tokens, 'completion_tokens': usage.completion_tokens,
                                    'actual_cost_usd': str(cost), 'state': 'COMPLETED',
                                    'generation_id':generation_id,'sent_at_utc':sent_at,
                                    'observed_at_utc':datetime.now(timezone.utc).isoformat(),
                                    'provider_http_decode_ms':round((time.perf_counter()-began)*1000,3),
                                    'max_tokens':output,'temperature':kwargs.get('temperature')})
            if self.audit_enabled:print(json.dumps({'m7_provider_observation':self.safe_calls[-1]}),flush=True)
            if hasattr(self.budget, 'observation'):self.budget.observation(claim, self.safe_calls[-1])
            return response
        except Exception as exc:
            self.budget.unknown(claim)
            status=getattr(exc,'status_code',None)
            code=str(exc) if isinstance(exc,BudgetBlocked) and re.fullmatch('[A-Z_]{1,80}',str(exc)) else 'PROVIDER_DISPATCH_UNRESOLVED'
            self.safe_failures.append(dict(claim_id=claim,state='UNKNOWN',error_type=type(exc).__name__,
                safe_code=code,http_status=status if type(status) is int and 100<=status<=599 else None,
                generation_id=generation_id,sent_at_utc=sent_at,observed_at_utc=datetime.now(timezone.utc).isoformat(),
                provider_http_decode_ms=round((time.perf_counter()-began)*1000,3)))
            if self.audit_enabled:print(json.dumps({'m7_provider_observation':self.safe_failures[-1]}),flush=True)
            if hasattr(self.budget, 'observation'):self.budget.observation(claim, self.safe_failures[-1])
            raise BudgetBlocked('DEVELOPMENT_CALL_UNRESOLVED_NO_RETRY') from None

    def close(self):
        self.sdk.close()
