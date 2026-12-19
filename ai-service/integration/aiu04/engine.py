"""Generation-bound AIU-04 CPU engine; explicit dependencies, R4-A templates.

No env/client/store/model creation at import. Paid transport remains disabled.
"""
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import re
import time
from .context import ContextError
from .guard import CallSpec, GuardedTurn, GuardError
from .needs import empty_state, reduce_needs
from .vendor.money import explicit_budget
from .extraction import extract
from .dialogue import next_question
from .protocol import encode_result
from .verifier import ParseError, verify
from .vendor.dialogue_intents import detail_references
from aiu03.vendor.material_mapper import resolve_material
from aiu03.vendor.size_normalization import size_request_bounds
from src.color_mapper import resolve_color
from src.development_budget import BudgetBlocked


def ending(message):
    text=re.sub(r'[.!?,;]+',' ',message.casefold()).strip()
    return bool(re.fullmatch(r'(?:ok\s+|vâng\s+|dạ\s+)?(?:cảm ơn(?: bạn)?(?: nhiều)?|thế thôi|vậy thôi|để tôi suy nghĩ|thôi khỏi|không cần nữa|tạm biệt)',text))


def continuation(message):
    return bool(re.fullmatch(r'(?:cho (?:tôi|mình) )?(?:xem thêm|xem mẫu khác|gợi ý tiếp)[.! ]*',message.strip(),re.I))


def facts_reply(products,*,details=False):
    lines=[]
    for i,p in enumerate(products,1):
        line=f"{i}. {p.get('title') or p['product_id']} ({p['product_id']}): {p['effective_price_vnd']:,} VND."
        if details:
            for field,label in (('brand','Hãng'),('material','Chất liệu'),('color','Màu')):
                value=p.get(field)
                line+=f' {label}: {value if value else "catalog chưa có dữ kiện"}.'
        if p.get('relaxed_constraint'):line+=f" Gần phù hợp: đã nới {p['relaxed_constraint']}."
        lines.append(line)
    return '\n'.join(lines)


def engine_sha():
    root=Path(__file__).parent
    body=''.join(p.relative_to(root).as_posix()+hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(root.rglob('*.py')))
    return hashlib.sha256(body.encode()).hexdigest()


class Engine:
    def __init__(self,*,store,query,ranker,budget,client,binding,catalog_fence,clock=time.monotonic,format_observer=None,
                 turn_seconds=95,turn_resources=None,parity_observer=None):
        self.store,self.query,self.ranker,self.budget,self.client=store,query,ranker,budget,client
        self.binding,self.catalog_fence,self.clock=binding,catalog_fence,clock
        self.format_observer=format_observer
        self.parity_observer=parity_observer
        if type(turn_seconds) is not int or turn_seconds not in (95,420):raise ValueError('TURN_PROFILE_INVALID')
        if turn_resources is not None and turn_seconds!=420:raise ValueError('SERIAL_TURN_PROFILE_REQUIRED')
        self.turn_seconds,self.turn_resources=turn_seconds,turn_resources
        if binding.generation!=query.version:raise ContextError('ENGINE_GENERATION_BINDING_INVALID')
        self.sha=engine_sha()

    def _observe(self,event,**data):
        if self.parity_observer is not None:self.parity_observer(event,**data)

    def _fence(self):
        if not self.catalog_fence(self.binding):raise ContextError('CATALOG_PUBLICATION_CHANGED')

    def new_session(self):
        self._fence();return self.store.create_session(self.binding,empty_state())

    def authorize_turn(self,sid,tid,message,modes,phases):
        # Live composition must override this after durable dedupe/claim and
        # before metadata, reservations or dispatch. CPU fixtures stay local.
        if getattr(self.budget,'is_live',False) or getattr(self.client,'is_live',False):
            raise GuardError('AIU06_SCOPED_TURN_AUTHORIZATION_REQUIRED')

    def authorize_resources(self,sid,tid):
        # AIU07 binds model admission to the operator-selected conversation.
        # Existing synthetic and AIU06 compositions retain their own permits.
        pass

    def execute(self,sid,tid,message,modes):
        # Input failures precede claim/provider; no body or owner content in trace.
        if not isinstance(message,str) or not message.strip() or len(message)>2000:raise ParseError('MESSAGE_INVALID')
        if not isinstance(tid,str) or not re.fullmatch('[A-Za-z0-9-]{1,64}',tid):raise ParseError('TURN_ID_INVALID')
        message.encode('utf-8')
        self._fence()
        deadline=self.clock()+self.turn_seconds
        previous,revision=self.store.claim(sid,self.binding,tid,hashlib.sha256(message.encode()).hexdigest())
        state=deepcopy(previous); turn=None; resources=None; cleanup_unknown=False
        bge=bool(getattr(self.ranker,'bge_enabled',False))
        trace=dict(engine_version=getattr(self.ranker,'engine_version','aiu04-cpu-v1'),engine_sha256=self.sha,config_epoch=self.binding.config_epoch,
            catalog_version=self.query.version,publication_revision=self.binding.publication_revision,
            fx_snapshot_id=self.query.manifest.fx.id if self.query.manifest.fx else None,artifact_identity=self.ranker.identity,
            ranking_mode='not_run',verifier_status='NOT_RUN',evidence=[],dispatches=0,provider_usage=[],context_revision=revision,
            layer='GUARDED_PROVIDER' if getattr(self.client,'is_live',False) else 'SYNTHETIC_PROVIDER_BGE' if bge else 'SYNTHETIC_PROVIDER_CPU_CHECKPOINT')
        result=dict(protocol_version=2,session_id=sid,outcome='SUCCESS',action='SEARCH_PRODUCTS',reply='',slots=state['slots'],
            hard_constraints=state['hard'],recommended_products=[],warnings=[] if bge else ['RERANKER_OFF_CPU_CHECKPOINT'],trace=trace,error_code=None)
        try:
            self._observe('begin',sid=sid,tid=tid,message_sha256=hashlib.sha256(message.encode()).hexdigest(),context_revision=revision)
            # Durable claim/dedupe precedes capacity and model admission. The
            # resource owner must reap every child before a result can commit.
            self.authorize_resources(sid,tid)
            if self.turn_resources is not None:
                owner=self.turn_resources(sid,tid,deadline)
                owner.__enter__()
                resources=owner
            self.query.details([],modes) # validates modes even branches without search
            last=[{'product_id':i} for i in state['last_ids']]
            refs=detail_references(message,last)
            # A new literal shopping budget must not be consumed by an ordinal
            # detail reference in the same message.
            if explicit_budget(message) is not None:refs=None
            is_end=ending(message); is_more=continuation(message)
            phases=[] if is_end or refs is not None else ['verifier'] if is_more else ['extraction','verifier']
            if phases:
                self.authorize_turn(sid,tid,message,modes,phases)
                from .provider import CEILINGS,INPUT_BYTES
                bounds={'extraction':'0.014','verifier':'0.016'}
                turn=GuardedTurn(self.budget,self.client,[CallSpec(p,input_bytes=INPUT_BYTES[p],output_tokens=CEILINGS[p],synthetic_bound=bounds[p]) for p in phases],deadline=deadline,
                    before_dispatch=lambda:(self._fence(),self.store.dispatched(sid,tid)),clock=self.clock)
            if is_end:
                state['ended']=True; result.update(action='END_SESSION',reply='Cảm ơn bạn. Khi cần tư vấn tiếp, bạn có thể nêu nhu cầu mới.')
            elif refs is not None:
                products=self.query.details(refs,modes)
                if not refs or len(products)!=len(refs):
                    result.update(action='CLARIFY_PRODUCT',reply='Mẫu bạn nhắc chưa xác định được hoặc không còn đủ điều kiện tư vấn. Bạn chọn mã hoặc số thứ tự khác nhé?')
                else:
                    products=[dict(p,relaxed_constraint=state.get('last_relaxed',{}).get(p['product_id'])) for p in products]
                    result.update(action='PRODUCT_DETAILS',reply=facts_reply(products,details=True))
                    result['warnings'].append('MISSING_CATALOG_FACTS')
                    self._cards(result,products,{},details=True)
            else:
                if not is_more:
                    update=extract(message,state,turn)
                    state=reduce_needs(state,update,message,brands=[p.attributes.get('brand') for p in self.query.products.values()],resolve_categories=self.query.resolve_categories)
                self._observe('needs',slots=deepcopy(state['slots']),hard=list(state['hard']))
                slots=state['slots']; state['ended']=False
                if not slots.get('category'):
                    result.update(action='ASK_HARD_SLOT',reply='Bạn muốn tìm loại sản phẩm gia dụng nào?')
                elif slots.get('product_size_text') and not size_request_bounds(slots['product_size_text']):
                    result.update(action='ASK_HARD_SLOT',reply='Bạn cho biết số đo sản phẩm kèm đơn vị và đủ chiều cần kiểm nhé?')
                elif 'color' in state['hard'] and slots.get('color') and resolve_color(slots['color']) is None:
                    result.update(action='CLARIFY_COLOR',reply='Bạn chọn màu cụ thể hoặc bỏ yêu cầu màu bắt buộc nhé?')
                elif 'material' in state['hard'] and slots.get('material') and resolve_material(slots['material']) is None:
                    result.update(action='CLARIFY_MATERIAL',reply='Chất liệu bắt buộc chưa rõ. Bạn chọn chất liệu cụ thể hoặc đổi thành ưu tiên nhé?')
                else:self._search(state,result,message,modes,turn,deadline)
            if self.clock()>deadline:raise GuardError('TURN_DEADLINE')
            self._fence()
            # Authoritative re-read catches FX expiry even after verifier/details.
            ids=[p['product_id'] for p in result['recommended_products']]
            current=self.query.details(ids,modes)
            if {p['product_id'] for p in current}!=set(ids):raise ContextError('CATALOG_ELIGIBILITY_CHANGED')
            if resources is not None:
                owner,resources=resources,None
                cleanup_unknown=True
                owner.__exit__(None,None,None)
                cleanup_unknown=False
            if self.clock()>deadline:raise GuardError('TURN_DEADLINE')
            result['slots']=deepcopy(state['slots']);result['hard_constraints']=list(state['hard'])
            state['history']=(state['history']+[dict(role='user',content=message),dict(role='assistant',content=result['reply'])])[-6:]
            trace['dispatches']=turn.dispatched if turn else 0;trace['context_revision']=revision+1
            trace['provider_usage']=list(turn.observations) if turn else []
            body=encode_result(result)
            self._observe('result',outcome=result['outcome'],action=result['action'],ids=ids,warnings=list(result['warnings']),
                          context_revision=revision+1,catalog_version=self.query.version,fx_snapshot_id=trace['fx_snapshot_id'],
                          slots=deepcopy(state['slots']),hard=list(state['hard']),
                          ranking_mode=trace['ranking_mode'],verifier_status=trace['verifier_status'],
                          matches={p['product_id']:(('near:'+p['relaxed_constraint']) if p['match_type']=='near' else 'hard_match')
                                   for p in result['recommended_products']})
            self.store.finish(sid,self.binding,tid,revision,outcome='COMMITTED',state=state,result_hash=hashlib.sha256(body).hexdigest())
            self._observe('committed',context_revision=revision+1)
            return result
        except Exception as exc:
            cleanup_unknown=cleanup_unknown or getattr(exc,'owned_pid',None) is not None
            if resources is not None:
                owner,resources=resources,None
                try:owner.__exit__(type(exc),exc,exc.__traceback__)
                except Exception as cleanup_error:
                    exc=cleanup_error;cleanup_unknown=True
            # Never swallow a guard/provider error as a valid empty search.
            outcome='UNKNOWN' if cleanup_unknown or turn and turn.unresolved else 'FAILED' if turn and turn.dispatched else 'REJECTED'
            safe_code=str(exc) if isinstance(exc,(ContextError,GuardError,ParseError,BudgetBlocked)) and re.fullmatch('[A-Z0-9_]{1,80}',str(exc)) else type(exc).__name__
            from .guard import ProviderRejected
            retryable=isinstance(exc,ProviderRejected) and outcome=='FAILED'
            reply=('Dịch vụ AI đang giới hạn yêu cầu. Nhu cầu trước đó vẫn được giữ. Vui lòng chờ ít nhất '
                   +str(exc.retry_after_seconds)+' giây rồi chủ động gửi lại tin nhắn; hệ thống không tự gửi lại.') if retryable else 'Lượt này chưa có kết quả hợp lệ. Không tự gửi lại; kiểm trạng thái trước khi tiếp tục.'
            result.update(outcome=outcome,action='RETRY',reply=reply,
                slots=previous['slots'],hard_constraints=previous['hard'],recommended_products=[],error_code=safe_code)
            trace.update(context_revision=revision,dispatches=turn.dispatched if turn else 0)
            trace['provider_usage']=list(turn.observations) if turn else []
            try:self.store.finish(sid,self.binding,tid,revision,outcome=outcome)
            except ContextError:result['outcome']='UNKNOWN';result['error_code']='CONTEXT_COMMIT_UNRESOLVED'
            if self.format_observer is not None and hasattr(exc,'diagnostic'):
                try:self.format_observer(tid,exc.diagnostic)
                except OSError as diagnostic_error:
                    # Secondary telemetry failure must not replace the schema
                    # rejection or imply that the settled call was refunded.
                    import warnings
                    warnings.warn('FORMAT_DIAGNOSTIC_IO_ERROR_'+type(diagnostic_error).__name__,RuntimeWarning)
            encode_result(result)
            if self.parity_observer is not None:
                try:self._observe('error',outcome=result['outcome'],error_code=result['error_code'])
                except (OSError,ValueError):
                    # The primary failure stays visible; missing sidecar is UNKNOWN.
                    import warnings
                    warnings.warn('M9A_TRACE_INCOMPLETE',RuntimeWarning)
            return result
        finally:
            if turn:turn.close()

    def _cards(self,result,products,checks,*,details=False):
        allowed=('product_id','content_revision','catalog_version','fx_snapshot_id','effective_price_vnd','pricing_mode','title','brand','material','color')
        result['recommended_products']=[]
        for p in products[:5]:
            card={k:p.get(k) for k in allowed}
            card['source_price_usd']=str(p['source_price_usd']) if p.get('source_price_usd') is not None else None
            card['match_type']='near' if p.get('relaxed_constraint') else 'hard_match'
            card['evidence']=checks.get(p['product_id'],[])
            if p.get('relaxed_constraint'):card['relaxed_constraint']=p['relaxed_constraint']
            result['recommended_products'].append(card)

    def _search(self,state,result,message,modes,turn,deadline):
        slots=state['slots']; hard=set(state['hard']); categories=self.query.resolve_categories(slots['category'])
        global_mode=not categories and bool(slots.get('retrieval_query'))
        if not categories and not global_mode:
            result.update(action='CLARIFY_CATEGORY',reply='Mình chưa xác định được loại hàng trong catalog. Bạn mô tả loại sản phẩm cụ thể hơn nhé?');return
        candidates=self.query.filter(slots,hard,modes,excluded_ids=state['shown'],allow_global=global_mode)
        relaxed=None
        if not candidates and not global_mode and not state['shown'] and slots.get('price_range'):
            relaxed='price_range'
            candidates=self.query.near(slots,hard,modes,relaxed_field=relaxed)
        if not candidates:
            action='CATALOG_EXHAUSTED' if state['shown'] else 'SEARCH_PRODUCTS'
            result.update(action=action,reply='Chưa có mẫu khác trong phạm vi đã tìm theo tiêu chí hiện tại.' if state['shown'] else 'Chưa tìm thấy sản phẩm đủ điều kiện theo tiêu chí hiện tại.')
            if state['shown']:result['warnings'].append('SCOPED_EXHAUSTED')
            return
        ranked=self.ranker(candidates,modes,slots.get('retrieval_query') or slots['category'],deadline=deadline,top_k=12)
        self._fence()
        if not ranked:raise ParseError('RANKED_CANDIDATES_UNAVAILABLE')
        ranked_ids=[p['product_id'] for p in ranked]
        if len(ranked_ids)>12 or len(set(ranked_ids))!=len(ranked_ids) or not set(ranked_ids)<={p['product_id'] for p in candidates}:
            raise ParseError('RANKED_ID_OUTSIDE_CANDIDATES')
        self._observe('search_rank',ids=list(ranked_ids))
        authoritative={p['product_id']:p for p in self.query.details(ranked_ids,modes)}
        if set(authoritative)!=set(ranked_ids):raise ContextError('CATALOG_ELIGIBILITY_CHANGED')
        ranked=[authoritative[i] for i in ranked_ids]
        # rank returns authoritative facts; attach only the chosen relaxation.
        if relaxed:ranked=[dict(p,relaxed_constraint=relaxed) for p in ranked]
        selected,audit=verify(ranked,slots,message,turn,dialogue_state=state)
        result['trace'].update(ranking_mode=getattr(self.ranker,'ranking_mode','hybrid_rrf'),verifier_status=audit['status'],evidence=audit['items'])
        if audit['status']=='PARTIAL':result['warnings'].append('PARTIAL_VERIFICATION')
        if global_mode:result['warnings'].append('GLOBAL_TYPE_AUDIT')
        if relaxed and selected:result['warnings'].append('NEAR_MATCH')
        if selected:
            self._cards(result,selected,{r['product_id']:r['evidence'] for r in audit['items']})
            result['reply']=facts_reply(selected)
            ids=[p['product_id'] for p in selected]
            state['shown']=list(dict.fromkeys(state['shown']+ids));state['last_ids']=ids
            state['last_relaxed']={p['product_id']:p.get('relaxed_constraint') for p in selected}
        else:
            result.update(reply='Chưa xác minh được sản phẩm đáp ứng đủ nhu cầu trong các ứng viên vừa tìm.')
            result['warnings'].append('NO_VERIFIED_MATCH')
        asked,question=next_question(state,selected,audit,message)
        if question:
            result['reply']+='\n\n'+question;state['questions']+=1;state['asked'].append(asked)
            if not selected:result['action']='CLARIFY_NEED'
