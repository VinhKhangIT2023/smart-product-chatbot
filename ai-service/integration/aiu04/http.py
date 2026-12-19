"""H4-A internal v2 writer. Staging synthetic mode only; no web consumer here."""
from contextlib import asynccontextmanager
import hmac
import re
from uuid import UUID
from fastapi import FastAPI,Request
from fastapi.responses import Response
from starlette.concurrency import run_in_threadpool
from .context import Binding,ContextError,CleanupWorker
from .protocol import encode_result
from .verifier import ParseError,strict_json
import json


def canonical_uuid(value):
    if not isinstance(value,str):raise ParseError('UUID_INVALID')
    try:
        if str(UUID(value))!=value:raise ValueError()
    except ValueError:raise ParseError('UUID_INVALID') from None
    return value


def binding_input(value):
    keys={'owner_boundary','security_revision','engine_epoch','config_epoch','catalog_version','publication_revision'}
    if not isinstance(value,dict) or set(value)!=keys:raise ParseError('BINDING_SCHEMA_INVALID')
    owner=value['owner_boundary']
    if not isinstance(owner,str) or not re.fullmatch('[!-~]{1,128}',owner):raise ParseError('OWNER_BOUNDARY_INVALID')
    for key in ('engine_epoch','config_epoch'):
        if not isinstance(value[key],str) or not re.fullmatch('[A-Za-z0-9_.-]{1,128}',value[key]):raise ParseError('EPOCH_INVALID')
    for key in ('security_revision','publication_revision'):
        if type(value[key]) is not int or not 0<=value[key]<=2**63-1:raise ParseError('REVISION_INVALID')
    return Binding(owner,value['security_revision'],value['engine_epoch'],value['config_epoch'],canonical_uuid(value['catalog_version']),value['publication_revision'])


def parse_request(raw,*,turn):
    try:value=strict_json(raw.decode('utf-8',errors='strict'),limit=32768)
    except UnicodeError:raise ParseError('UTF8_INVALID') from None
    fields={'protocol_version','binding','allowed_pricing_modes'}|({'session_id','client_turn_id','message'} if turn else set())
    if not isinstance(value,dict) or set(value)!=fields or type(value['protocol_version']) is not int or value['protocol_version']!=2:raise ParseError('PROTOCOL_CAPABILITY_INVALID')
    binding=binding_input(value['binding'])
    modes=value['allowed_pricing_modes']
    if not isinstance(modes,list) or not 1<=len(modes)<=2 or any(not isinstance(m,str) or m not in ('FIXED_VND','USD_DERIVED') for m in modes) or len(set(modes))!=len(modes):raise ParseError('MODES_INVALID')
    if turn:
        canonical_uuid(value['session_id']);canonical_uuid(value['client_turn_id'])
        if not isinstance(value['message'],str):raise ParseError('MESSAGE_INVALID')
        value['message']=value['message'].strip()
        if not 1<=len(value['message'])<=2000:raise ParseError('MESSAGE_INVALID')
        try:value['message'].encode('utf-8',errors='strict')
        except UnicodeError:raise ParseError('UTF8_INVALID') from None
    return value,binding


def create_app(*,token,store,engine_factory,engine_epoch,config_epoch,catalog_status=None,local_admission=None,
               composition='CPU_SYNTHETIC',bge_ready=None,live_grant=None,serial_ready=None):
    if composition not in ('CPU_SYNTHETIC','BGE_SYNTHETIC','BGE_LIVE','BGE_SERIAL_SYNTHETIC','BGE_SERIAL_LIVE'):raise ValueError('LIVE_RUNTIME_AUTHORIZATION_NOT_IMPLEMENTED')
    serial=composition in ('BGE_SERIAL_SYNTHETIC','BGE_SERIAL_LIVE')
    if serial:
        from aiu06.serial_product import SerialProduct
        if bge_ready is not None or not isinstance(getattr(serial_ready,'__self__',None),SerialProduct) or serial_ready.__func__ is not SerialProduct.ready:
            raise ValueError('SERIAL_CONCRETE_READINESS_REQUIRED')
    elif serial_ready is not None:raise ValueError('SERIAL_COMPOSITION_REQUIRED')
    live=composition in ('BGE_LIVE','BGE_SERIAL_LIVE');bge=composition!='CPU_SYNTHETIC'
    if live:
        from aiu06.authorization import LiveGrant
        from aiu07.authorization import SessionGrant
        from continuous_demo.authorization import ContinuousGrant
        if type(live_grant) not in (LiveGrant,SessionGrant,ContinuousGrant):raise ValueError('LIVE_CONCRETE_GRANT_REQUIRED')
        grant_serial=type(live_grant) in (SessionGrant,ContinuousGrant) or live_grant.manifest['schema']=='aiu06-paid-grant-v2-serial'
        if grant_serial!=serial:raise ValueError('LIVE_PROFILE_GRANT_MISMATCH')
    elif live_grant is not None:raise ValueError('LIVE_GRANT_COMPOSITION_MISMATCH')
    provider_mode='GUARDED_SHARED_LEDGER' if live else 'SYNTHETIC_NO_PAID_GRANT'
    if not isinstance(token,str) or not re.fullmatch('[A-Za-z0-9_-]{43,128}',token):raise ValueError('SERVICE_TOKEN_INVALID')
    expected=('Bearer '+token).encode('ascii');cleanup=CleanupWorker(store)
    @asynccontextmanager
    async def lifespan(app):
        cleanup.start()
        try:yield
        finally:cleanup.stop()
    app=FastAPI(lifespan=lifespan,docs_url=None,redoc_url=None,openapi_url=None)
    app.state.cleanup=cleanup
    def response(value,status=200):
        body=value if isinstance(value,bytes) else json.dumps(value,ensure_ascii=False,allow_nan=False).encode('utf-8')
        return Response(body,status_code=status,media_type='application/json',headers={'Cache-Control':'no-store'})
    def error(code,status):return response(dict(protocol_version=2,outcome='REJECTED',error_code=code),status)
    @app.middleware('http')
    async def guard(request,call_next):
        auth=[v for k,v in request.scope['headers'] if k.lower()==b'authorization']
        if len(auth)!=1 or not hmac.compare_digest(auth[0],expected):return error('AUTHENTICATION_REQUIRED',401)
        if any(k.lower()==b'origin' for k,v in request.scope['headers']):return error('BROWSER_CALL_FORBIDDEN',403)
        try:return await call_next(request)
        except ParseError as exc:return error(str(exc),422)
        except ContextError as exc:
            code=str(exc)
            return error(code,503 if code.startswith('CONTEXT_STORE_') or code.startswith('CONTEXT_ROLLBACK') else 409)
        except Exception:return error('DEPENDENCY_UNAVAILABLE',503)
    async def body(request):
        if request.headers.get('content-type','').split(';')[0].strip().lower()!='application/json':return None,error('CONTENT_TYPE_INVALID',415)
        lengths=[v for k,v in request.scope['headers'] if k.lower()==b'content-length']
        if len(lengths)>1 or lengths and (not lengths[0].isdigit() or int(lengths[0])>32768):return None,error('BODY_BOUND_INVALID',413)
        data=bytearray()
        async for piece in request.stream():
            if len(data)+len(piece)>32768:return None,error('BODY_BOUND_INVALID',413)
            data.extend(piece)
        return bytes(data),None
    def engine(value,binding):
        if binding.engine_epoch!=engine_epoch or binding.config_epoch!=config_epoch:raise ParseError('ENGINE_CONFIG_CAPABILITY_MISMATCH')
        target=engine_factory(binding)
        # This staging app must never turn a capability bit into paid authority.
        from .guard import ScriptedClient
        from .provider import FixtureOpenRouterClient,OpenRouterClient
        if live:
            from aiu06.live_engine import LiveEngine
            if type(target) is not LiveEngine or target.live_grant is not live_grant:raise ParseError('LIVE_ENGINE_BINDING_REQUIRED')
            if type(target.client) is not OpenRouterClient or not target.client.is_live or not target.budget.is_live:raise ParseError('LIVE_SHARED_ACCOUNTING_REQUIRED')
            if target.client.authorize_live is not live_grant or target.budget.authorize_live is not live_grant:raise ParseError('LIVE_AUTHORIZATION_BINDING_MISMATCH')
        elif type(target.client) not in (ScriptedClient,FixtureOpenRouterClient,OpenRouterClient) or getattr(target.client,'is_live',False):raise ParseError('PAID_RUNTIME_NOT_APPROVED')
        if bool(getattr(target.ranker,'bge_enabled',False))!=bge:raise ParseError('RANKER_COMPOSITION_MISMATCH')
        if serial:
            if (type(target.ranker) is not SerialProduct or target.ranker is not serial_ready.__self__ or target.turn_seconds!=420 or target.store.turn_lease_seconds!=480 or
                getattr(target.turn_resources,'__self__',None) is not target.ranker or getattr(target.turn_resources,'__func__',None) is not SerialProduct.turn_resources):
                raise ParseError('SERIAL_ENGINE_BINDING_REQUIRED')
        elif bge and (bge_ready is None or bge_ready() is not True):raise ParseError('BGE_NOT_WARM')
        return target
    @app.get('/chat/capabilities')
    def capabilities():
        value=dict(protocol_version=2,engine_epoch=engine_epoch,config_epoch=config_epoch,provider_mode=provider_mode,bge='BGE_V2_M3_CPU_FP32_SERIAL' if serial else 'BGE_V2_M3_CPU_FP32' if bge else 'OFF_CPU_CHECKPOINT',session_bootstrap=True)
        # A missing metadata reader stays explicitly incomplete, never ready.
        if catalog_status is not None:value.update(catalog_status())
        return response(value)
    @app.get('/chat/admission')
    def admission():
        if serial and serial_ready() is not True:
            return response(dict(protocol_version=2,engine_epoch=engine_epoch,config_epoch=config_epoch,
                provider_mode=provider_mode,available=False,code='SERIAL_PRODUCT_NOT_READY'))
        if bge and not serial and (bge_ready is None or bge_ready() is not True):
            return response(dict(protocol_version=2,engine_epoch=engine_epoch,config_epoch=config_epoch,
                provider_mode=provider_mode,available=False,code='BGE_NOT_WARM'))
        if live:
            gate=live_grant.local_admission()
            if not gate['available']:return response(dict(protocol_version=2,engine_epoch=engine_epoch,config_epoch=config_epoch,provider_mode=provider_mode,**gate))
        value=local_admission() if local_admission is not None else dict(available=False,code='LOCAL_ADMISSION_NOT_CONFIGURED')
        if (not isinstance(value,dict) or set(value)!={'available','code'} or type(value['available']) is not bool
                or not isinstance(value['code'],str) or not re.fullmatch('[A-Z_]{1,80}',value['code'])):
            return error('LOCAL_ADMISSION_INVALID',503)
        return response(dict(protocol_version=2,engine_epoch=engine_epoch,config_epoch=config_epoch,
            provider_mode=provider_mode,**value))
    @app.post('/chat/sessions')
    async def sessions(request:Request):
        raw,fail=await body(request)
        if fail is not None:return fail
        value,binding=parse_request(raw,turn=False)
        target=engine(value,binding)
        sid=await run_in_threadpool(target.new_session)
        return response(dict(protocol_version=2,outcome='SUCCESS',session_id=sid,context_changed=True))
    @app.post('/chat')
    async def chat(request:Request):
        raw,fail=await body(request)
        if fail is not None:return fail
        value,binding=parse_request(raw,turn=True)
        target=engine(value,binding)
        result=await run_in_threadpool(target.execute,value['session_id'],value['client_turn_id'],value['message'],value['allowed_pricing_modes'])
        status={'SUCCESS':200,'REJECTED':503,'FAILED':502,'UNKNOWN':504}[result['outcome']]
        return response(encode_result(result),status)
    return app
