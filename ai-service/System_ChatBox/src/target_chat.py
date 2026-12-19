"""Generation-bound target chat, preserving source slot/action/near semantics.

RAM state is committed only after a complete bounded reply. Web owns history,
ownership and uncertainty; a provider fault is never a reason to repeat POST.
"""
from copy import deepcopy
from dataclasses import dataclass
from decimal import Decimal
import hashlib
import os
from threading import Lock

from .catalog_artifacts import artifact_path
from .catalog_control import MAX_RESPONSE
from .catalog_matching import GenerationMatching
from .catalog_query import GenerationQuery
from .catalog_store import CatalogConflict, encoded
from .catalog_validation import MODES, eligible, fields, raw_json, require, text, uuid
from .chat_binding import CURRENT, ChatBinding, ChatUnavailable
from .development_budget import MODEL
from .session_manager import SessionManager
from .size_normalization import parse_size_request


@dataclass(frozen=True)
class Generation:
    version: str
    revision: int
    manifest: object
    matching: object
    query: object


class GenerationRegistry:
    def __init__(self, service, artifacts, reader):
        self.service,self.artifacts,self.reader=service,artifacts,reader
        self._cache={}
        self._lock=Lock()

    def current(self, version):
        pointer=self.service.control.pointer()
        if pointer['active_version']!=version:
            raise CatalogConflict('CATALOG_VERSION_MISMATCH')
        row,attempt=self.service.control.proof_record(version)
        require(row['manifest_sha256']==pointer['manifest_sha256'],'CATALOG_ACTIVE_HASH_MISMATCH')
        self.service.ensure_verified(version,attempt,row['proof_body'])
        key=(version,attempt,hashlib.sha256(row['proof_body']).hexdigest())
        with self._lock:
            if key not in self._cache:
                import chromadb
                from chromadb.config import Settings
                manifest,products=self.reader.snapshot(version)
                path=artifact_path(self.artifacts.root,version,attempt)
                collections={name:chromadb.PersistentClient(path=str(path/name),settings=Settings(anonymized_telemetry=False,allow_reset=False)).get_collection(name,embedding_function=None)
                             for name in ('products','categories')}
                matching=GenerationMatching(version,manifest,products,self.artifacts,collections['products'],collections['categories'],self.reader.clock)
                query=GenerationQuery(self.reader,version,manifest,matching.resolve_categories,parse_size=parse_size_request,size_tolerance=.20)
                self._cache[key]=(manifest,matching,query)
            manifest,matching,query=self._cache[key]
        # Revision is a publication epoch; historical rollback to the same
        # UUID must not resurrect an old context from a different epoch.
        return Generation(version,pointer['revision'],manifest,matching,query)


def chat_input(body):
    value=raw_json(body,limit=32*1024)
    fields(value,('message','catalog_version','allowed_pricing_modes'),('session_id',))
    uuid(value['catalog_version'])
    message=text(value['message'],limit=8000)
    require(0<len(message)<=2000 and bool(message.strip()),'CHAT_MESSAGE_INVALID')
    sid=value.get('session_id')
    require(sid is None or isinstance(sid,str) and 1<=len(sid)<=128 and all(33<=ord(c)<=126 for c in sid),'CHAT_SESSION_ID_INVALID')
    modes=value['allowed_pricing_modes']
    require(isinstance(modes,list) and 1<=len(modes)<=2 and
            all(isinstance(mode,str) and mode in MODES for mode in modes) and len(modes)==len(set(modes)),
            'CATALOG_ALLOWED_MODES_INVALID')
    return dict(message=message,session_id=sid,catalog_version=value['catalog_version'],modes=tuple(modes))


class TargetChat:
    def __init__(self, registry, source, client=None, *, model=MODEL):
        self.registry,self.source,self.client,self.model=registry,source,client,model
        self._sessions={}
        self._turn_lock=Lock()

    def _admit_provider(self):
        if self.client is None:raise ChatUnavailable('CHAT_PROVIDER_DISABLED')
        admission=self.client.preflight()
        if hasattr(self.client.budget if hasattr(self.client, 'budget') else None, 'admit_turn'):
            self.client.budget.admit_turn(admission['whole_context_reserved_usd'])
            return
        batch=admission['batch'];remaining=Decimal(batch['budget_usd'])-Decimal(batch['actual_reported_usd'])
        if batch.get('expired', False) or batch['unresolved'] or batch['max_requests']-batch['claims']<2 or remaining<Decimal(admission['whole_context_reserved_usd'])*2:
            raise ChatUnavailable('CHAT_DEVELOPMENT_BUDGET_NOT_READY')

    def execute(self, value):
        # Only a controlled development processor is enabled at this point;
        # serialize both Qwen calls instead of racing the shared batch ledger.
        if not self._turn_lock.acquire(blocking=False):
            raise CatalogConflict('CHAT_BUSY')
        try:
            generation=self.registry.current(value['catalog_version'])
            self._admit_provider() # No RAM mutation on rejected admission.
            sid=value['session_id'];manager=SessionManager()
            prior=self._sessions.get(sid)
            if prior is not None and prior[:2]==(generation.version,generation.revision):
                manager._sessions[sid]=deepcopy(prior[2])
            binding=ChatBinding(generation,manager,value['modes'],self.client,self.model)
            token=CURRENT.set(binding)
            try:
                began_with_fx=generation.manifest.fx is not None and generation.manifest.fx.available(generation.query.store.clock())
                result=self.source.chat(self.source.ChatRequest(session_id=sid,message=value['message']))
                body=result.model_dump(mode='json')
                now=generation.query.store.clock()
                if began_with_fx and 'USD_DERIVED' in value['modes'] and not generation.manifest.fx.available(now):
                    raise ChatUnavailable('CHAT_PRICING_ELIGIBILITY_CHANGED')
                for item in body['recommended_products']:
                    product=generation.matching.products.get(item.get('product_id'))
                    require(product is not None and eligible(product,value['modes'],generation.manifest.fx,now),
                            'CATALOG_RESPONSE_ELIGIBILITY_MISMATCH')
                    require(item.get('effective_price_vnd')==product.price_vnd,'CATALOG_RESPONSE_VND_MISMATCH')
                body.update(catalog_version=generation.version,fx_snapshot_id=generation.manifest.fx.id if generation.manifest.fx else None)
                response=encoded(body)
                require(len(response)<=MAX_RESPONSE,'CHAT_RESPONSE_SIZE_LIMIT')
                state=manager.get_session(body['session_id'])
                require(state is not None,'CHAT_CONTEXT_RESULT_MISSING')
                self._sessions[state.session_id]=(generation.version,generation.revision,state)
                return response
            except Exception:
                # Web classifies any post-dispatch failure conservatively as
                # UNKNOWN. A failed context cannot later continue silently.
                if sid is not None:self._sessions.pop(sid,None)
                raise ChatUnavailable('CHAT_TURN_UNAVAILABLE_NO_RETRY') from None
            finally:CURRENT.reset(token)
        finally:self._turn_lock.release()


def mount_chat(app, target):
    from fastapi import Request
    from fastapi.responses import Response
    from starlette.concurrency import run_in_threadpool

    @app.get('/chat/admission')
    async def admission():
        # Protected by the same service-token middleware as /chat. Local
        # ledger only: no provider GET/POST, prompt, key or raw usage exposed.
        def state():
            from .development_budget import BudgetBlocked
            budget=getattr(target.client,'budget',None)
            if budget is None or not hasattr(budget,'admit_turn'):
                return dict(available=False,code='STANDING_POLICY_REQUIRED')
            try:
                budget.admit_turn('0.012')
                return dict(available=True,code='READY')
            except BudgetBlocked as failure:
                allowed={'STANDING_DAILY_CALL_LIMIT','STANDING_BUDGET_EXHAUSTED','STANDING_PROVIDER_COOLDOWN'}
                code=str(failure)
                return dict(available=False,code=code if code in allowed else 'STANDING_UNAVAILABLE')
        return await run_in_threadpool(state)

    @app.post('/chat')
    async def chat(request:Request):
        require(request.headers.get('content-type','').split(';',1)[0].strip().lower()=='application/json','CHAT_CONTENT_TYPE_INVALID')
        body=bytearray()
        async for piece in request.stream():
            require(len(body)+len(piece)<=32*1024,'CHAT_BODY_SIZE_INVALID')
            body.extend(piece)
        value=chat_input(bytes(body))
        result=await run_in_threadpool(target.execute,value)
        return Response(result,media_type='application/json')


def create_target_app(service, artifacts, reader, token, *, client=None, worker_enabled=True):
    # Keep the delivered demo entry point separate. Target startup must never
    # load a real .env, construct an unguarded SDK or use its legacy root DSN.
    os.environ['PYTHON_DOTENV_DISABLED']='1'
    os.environ['QWEN_API_KEY']=''
    import main as source
    from .catalog_sync import create_catalog_app
    target=TargetChat(GenerationRegistry(service,artifacts,reader),source,client)
    app=create_catalog_app(service,token,worker_enabled=worker_enabled)
    mount_chat(app,target)
    return app,target
