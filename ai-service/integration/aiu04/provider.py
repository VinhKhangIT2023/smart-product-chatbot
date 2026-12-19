"""D3b-A OpenRouter adapter; explicit credential/transport/authorization injection.

No I/O on import, no retry/fallback, and no default permission for live traffic.
Current launchers construct only mock transports. AIU-06 must supply a verified
approval and compatible-reader gate before a live client can even be created.
"""
from dataclasses import dataclass
from decimal import Decimal, ROUND_CEILING
import json
import hashlib
import logging
import re
import threading
import time
from uuid import uuid4
import httpx
from .guard import ProviderReply, GuardError, ProviderRejected

MODEL='qwen/qwen3.8-27b'
ENDPOINT='chutes/fp8'
PROVIDER_NAME='Chutes'
PRICES=(Decimal('0.00000004'),Decimal('0.00000135'))
CONTEXT=262144
POST_SECONDS=120
CEILINGS={'extraction':1800,'verifier':3200}
INPUT_BYTES={'extraction':48*1024,'verifier':64*1024}
BASE='https://openrouter.ai/api/v1'


def refusal_diagnostic(payload):
    """Content-free categories only: no raw errors, IDs, headers or prompts."""
    error=payload.get('error',{}) if isinstance(payload,dict) else {}
    if not isinstance(error,dict):error={}
    metadata=error.get('metadata',{})
    if not isinstance(metadata,dict):metadata={}
    text=' '.join(v[:8192] for v in (error.get('message'),metadata.get('raw')) if isinstance(v,str)).casefold()
    limit=metadata.get('limit_source')
    known={'openrouter_in_flight_budget','openrouter_key_limit','openrouter_credits'}
    return dict(limit_source=limit if isinstance(limit,str) and limit in known else 'UNSPECIFIED',
        upstream_near_ai=metadata.get('provider_name')=='Near AI',
        terms={key:bool(re.search(pattern,text)) for key,pattern in {
            'rate':r'rate.?limit|too many requests','credit':r'credit|balance|billing',
            'quota':r'quota|daily limit|monthly limit','capacity':r'capacity|overload|busy|unavailable',
            'tokens':r'token','requests':r'request','context':r'context|too long',
            'gateway':r'cloudflare|captcha|challenge'}.items()})


def endpoint_bounds(data):
    if not isinstance(data,dict) or data.get('id')!=MODEL:raise GuardError('ENDPOINT_MODEL_CHANGED')
    endpoints=data.get('endpoints',[])
    if not isinstance(endpoints,list) or any(not isinstance(e,dict) for e in endpoints):raise GuardError('ENDPOINT_SCHEMA_INVALID')
    selected=[e for e in endpoints if e.get('tag')==ENDPOINT]
    if len(selected)!=1:raise GuardError('ENDPOINT_NOT_UNIQUE')
    e=selected[0]
    if (e.get('model_id')!=MODEL or e.get('status')!=0 or type(e.get('context_length')) is not int
            or not 1<=e['context_length']<=CONTEXT or type(e.get('max_completion_tokens')) is not int or e['max_completion_tokens']<3200
            or not {'max_tokens','reasoning','temperature','response_format'}<=set(e.get('supported_parameters',[]))):
        raise GuardError('ENDPOINT_CAPABILITY_CHANGED')
    prices=e.get('pricing',{})
    try:
        parsed={k:Decimal(str(v)) for k,v in prices.items()}
        if any(not v.is_finite() or v<0 for v in parsed.values()):raise ValueError()
        if parsed['prompt']>PRICES[0] or parsed['completion']>PRICES[1] or parsed.get('input_cache_read',0)>PRICES[0]:raise ValueError()
        if any(v!=0 for k,v in parsed.items() if k not in ('prompt','completion','input_cache_read','discount')):raise ValueError()
    except (ArithmeticError,KeyError,ValueError,AttributeError,TypeError):raise GuardError('ENDPOINT_BILLING_CHANGED') from None
    return {phase:((Decimal(CONTEXT)*PRICES[0]+Decimal(output)*PRICES[1])*Decimal('1.05')).quantize(Decimal('.001'),rounding=ROUND_CEILING) for phase,output in CEILINGS.items()}


def key_remaining(data):
    try:
        if not isinstance(data,dict) or data.get('is_management_key') or data.get('is_provisioning_key'):raise ValueError()
        remaining,limit=(Decimal(str(data[k])) for k in ('limit_remaining','limit'))
        if not remaining.is_finite() or not limit.is_finite() or not 0<remaining<=limit:raise ValueError()
    except (ArithmeticError,KeyError,TypeError,ValueError):raise GuardError('KEY_QUOTA_NOT_READY') from None
    return remaining


def decode(body):
    def pairs(rows):
        data={}
        for key,value in rows:
            if key in data:raise GuardError('PROVIDER_DUPLICATE_FIELD')
            data[key]=value
        return data
    try:
        return json.loads(body.decode('utf-8',errors='strict'),parse_float=str,object_pairs_hook=pairs,
            parse_constant=lambda _:(_ for _ in ()).throw(GuardError('PROVIDER_NONFINITE')))
    except (ValueError,UnicodeError,RecursionError):raise GuardError('PROVIDER_JSON_INVALID') from None


@dataclass(frozen=True)
class Preparation:
    ticket: str
    phase: str
    bounds: dict
    key_remaining: Decimal | None
    deadline: float


class OpenRouterClient:
    def __init__(self,*,key=None,transport=None,authorize_live=None,clock=time.monotonic):
        self.is_live=type(transport) is not httpx.MockTransport
        if self.is_live:
            if transport is not None or not callable(authorize_live):raise GuardError('AIU06_LIVE_GATE_REQUIRED')
            authorize_live() # No live HTTP client exists before approval check.
            if not isinstance(key,str) or not key or '\r' in key or '\n' in key:raise GuardError('PROVIDER_CREDENTIAL_REQUIRED')
        elif key is not None:raise GuardError('MOCK_MUST_NOT_RECEIVE_REAL_CREDENTIAL')
        self.clock,self.authorize_live=clock,authorize_live if self.is_live else None
        self.http=httpx.Client(transport=transport,verify=True,trust_env=False,follow_redirects=False,
            timeout=httpx.Timeout(POST_SECONDS,connect=3),headers={'Authorization':'Bearer '+(key if self.is_live else 'SYNTHETIC_KEY_NO_PROVIDER')})
        self.calls=[];self._tickets={};self._lock=threading.Lock()

    def _request(self,method,path,*,deadline,body=None):
        if self.authorize_live is not None:
            self.authorize_live()
            gate=getattr(self.authorize_live,'before_http',None)
            if not callable(gate):raise GuardError('AIU06_SCOPED_HTTP_AUTHORIZATION_REQUIRED')
            gate(method,path,body)
        remaining=deadline-self.clock()
        if remaining<=0:raise GuardError('DEADLINE_BEFORE_PROVIDER_HTTP')
        ceiling=min(30 if method=='GET' else POST_SECONDS,remaining)
        # Read bounded bytes before JSON decoding, including metadata errors.
        with self.http.stream(method,BASE+path,json=body,timeout=httpx.Timeout(ceiling,connect=min(3,ceiling))) as response:
            if response.status_code!=200:
                if method=='POST' and response.status_code==429:
                    # Confirm a pre-generation error, not partial output or an
                    # ambiguous disconnect. Never store error text/headers.
                    rejected=bytearray()
                    for piece in response.iter_bytes(chunk_size=4096):
                        if len(rejected)+len(piece)>8192:raise GuardError('PROVIDER_DISPATCH_UNRESOLVED_HTTP_429')
                        rejected.extend(piece)
                        if self.clock()>deadline:raise GuardError('PROVIDER_HTTP_DEADLINE')
                    try:payload=decode(bytes(rejected))
                    except GuardError:payload=None
                    # HTTP status is the gateway's refusal. Error envelopes may
                    # include user_id or an HTML gateway page. Reject any
                    # contradictory generation/usage before permitting recovery.
                    if isinstance(payload,dict) and (set(payload)&{'id','choices','usage'} or
                            isinstance(payload.get('error'),dict) and payload['error'].get('code',429) not in (429,'429')):
                        raise GuardError('PROVIDER_DISPATCH_UNRESOLVED_HTTP_429')
                    if payload is None or isinstance(payload,dict):
                        delay=response.headers.get('retry-after','')
                        delay=min(3600,max(1,int(delay))) if re.fullmatch(r'[0-9]{1,8}',delay) else 60
                        logging.getLogger(__name__).warning('PROVIDER_REFUSAL_DIAGNOSTIC %s',json.dumps(
                            dict(http_status=429,retry_after_seconds=delay,**refusal_diagnostic(payload)),sort_keys=True))
                        refusal=ProviderRejected(hashlib.sha256(rejected).hexdigest(),delay)
                        refusal.safe_diagnostic=refusal_diagnostic(payload)
                        raise refusal
                # Keep the numeric status in the existing safe error-code
                # channel. Never retain response bodies, headers or secrets.
                # A failed POST remains unresolved; this is not a refund.
                code='PROVIDER_METADATA_UNAVAILABLE' if method=='GET' else 'PROVIDER_DISPATCH_UNRESOLVED'
                raise GuardError(f'{code}_HTTP_{response.status_code}')
            chunks=bytearray()
            for piece in response.iter_bytes(chunk_size=65536):
                if len(chunks)+len(piece)>1024*1024:raise GuardError('PROVIDER_BODY_BOUND')
                chunks.extend(piece)
                if self.clock()>deadline:raise GuardError('PROVIDER_HTTP_DEADLINE')
        value=decode(bytes(chunks))
        if not isinstance(value,dict):raise GuardError('PROVIDER_SCHEMA_INVALID')
        return value

    def preflight(self,*,timeout):
        deadline=self.clock()+timeout
        value=self._request('GET','/models/'+MODEL+'/endpoints',deadline=deadline)
        return endpoint_bounds(value.get('data'))

    def admission(self,*,timeout):
        deadline=self.clock()+timeout
        key=self._request('GET','/key',deadline=deadline)
        endpoints=self._request('GET','/models/'+MODEL+'/endpoints',deadline=deadline)
        return dict(bounds=endpoint_bounds(endpoints.get('data')),key_remaining=key_remaining(key.get('data')))

    def prepare(self,phase,*,timeout):
        deadline=self.clock()+timeout
        admitted=self.admission(timeout=timeout)
        prepared=Preparation(str(uuid4()),phase,admitted['bounds'],admitted['key_remaining'],deadline)
        with self._lock:self._tickets[prepared.ticket]=prepared
        return prepared

    def dispatch(self,phase,messages,*,output_tokens,timeout,prepared):
        if phase not in CEILINGS or output_tokens!=CEILINGS[phase]:raise GuardError('PROVIDER_REQUEST_NOT_APPROVED')
        if (not isinstance(messages,list) or not messages or any(not isinstance(m,dict) or set(m)!={'role','content'}
                or m['role'] not in ('system','user','assistant') or not isinstance(m['content'],str) for m in messages)):
            raise GuardError('TEXT_ONLY_REQUEST_REQUIRED')
        if len(json.dumps(messages,ensure_ascii=False,allow_nan=False).encode('utf-8'))>INPUT_BYTES[phase]:raise GuardError('INPUT_BOUND_EXCEEDED')
        with self._lock:
            if not isinstance(prepared,Preparation) or self._tickets.pop(prepared.ticket,None) is not prepared or prepared.phase!=phase:
                raise GuardError('PROVIDER_PREFLIGHT_REQUIRED')
        body=dict(model=MODEL,messages=messages,max_tokens=output_tokens,temperature=0,reasoning={'enabled':False},
            response_format={'type':'json_object'},
            provider=dict(only=[ENDPOINT],order=[ENDPOINT],allow_fallbacks=False,require_parameters=True,data_collection='deny',
                max_price=dict(prompt=float(PRICES[0]*1000000),completion=float(PRICES[1]*1000000),request=0,image=0)))
        began=self.clock();deadline=min(prepared.deadline,began+timeout)
        with self._lock:self.calls.append(dict(phase=phase,model=MODEL,provider=ENDPOINT,max_tokens=output_tokens))
        data=self._request('POST','/chat/completions',body=body,deadline=deadline)
        if data.get('model')!=MODEL or data.get('provider')!=PROVIDER_NAME:raise GuardError('PROVIDER_IDENTITY_INVALID')
        usage=data.get('usage',{})
        if (not isinstance(usage,dict) or type(usage.get('prompt_tokens')) is not int or not 0<=usage['prompt_tokens']<=CONTEXT
                or type(usage.get('completion_tokens')) is not int or not 0<=usage['completion_tokens']<=output_tokens):raise GuardError('PROVIDER_USAGE_INVALID')
        generation=data.get('id')
        if generation is None and type(self) is FixtureOpenRouterClient:pass
        elif not isinstance(generation,str) or not re.fullmatch('[A-Za-z0-9_-]{1,128}',generation):raise GuardError('PROVIDER_GENERATION_ID_INVALID')
        try:
            cost=usage['cost']
            if type(cost) not in (str,int) or not Decimal(str(cost)).is_finite() or Decimal(str(cost))<0:raise ValueError()
            content=data['choices'][0]['message']['content']
            if not isinstance(content,str):raise ValueError()
        except (ValueError,ArithmeticError,KeyError,TypeError,IndexError):raise GuardError('PROVIDER_RESPONSE_INVALID') from None
        return ProviderReply(content,str(cost),usage['prompt_tokens'],usage['completion_tokens'],generation,MODEL,ENDPOINT,round((self.clock()-began)*1000,3))

    def discard(self,prepared):
        if prepared is not None:
            with self._lock:self._tickets.pop(prepared.ticket,None)

    def close(self):self.http.close()


class FixtureOpenRouterClient(OpenRouterClient):
    """Retain the earlier endpoint-only fixture, never permit live transport."""
    def __init__(self,transport):
        if type(transport) is not httpx.MockTransport:raise GuardError('D3B_PAID_SMOKE_NOT_APPROVED')
        super().__init__(transport=transport)

    def prepare(self,phase,*,timeout):
        deadline=self.clock()+timeout
        bounds=self.preflight(timeout=timeout)
        prepared=Preparation(str(uuid4()),phase,bounds,None,deadline)
        with self._lock:self._tickets[prepared.ticket]=prepared
        return prepared
