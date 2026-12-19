"""Actual target SQL/model/index/loopback HTTP. Provider choice is explicit.

Infrastructure mode uses synthetic Qwen, not simulated SQL or index. Qwen mode
uses at most four POSTs from the existing approved batch; never resets it.
"""
import argparse
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import hashlib
import json
import socket
import sys
from threading import Thread
import time
from types import SimpleNamespace
from uuid import uuid4

from build_baseline_guarded import PROJECT, ROOT
sys.path.insert(0,str(PROJECT))
from baseline_reuse import baseline_hash
from offline_model import load_model
from src.catalog_control import CatalogControl
from src.catalog_runtime import CatalogArtifacts
from src.catalog_store import CatalogStore
from src.catalog_sync import CatalogService
from src.catalog_validation import eligible, require
from src.local_mysql import connect_local
from src.target_chat import create_target_app, TargetChat

VERSION='03122b48-d778-4b52-bb51-e8b724cd0dc7'
EVIDENCE=ROOT/'docs/verification/evidence/2026-10-10-A06'
MESSAGES=[
 'Tôi cần cốc uống cà phê, ngân sách tối đa 500000 VND. Ưu tiên màu đen, chất liệu sứ, phong cách đơn giản và Ken Store; tất cả các sở thích này đều không bắt buộc.',
 'Dùng trên bàn làm việc; kích thước không quan trọng. Giữ ngân sách và các sở thích vừa nêu, hãy gợi ý sản phẩm.'
]


class SyntheticQwen:
    def __init__(self):
        self.extraction={};self.calls=[]
        self.chat=SimpleNamespace(completions=SimpleNamespace(create=self.create))
    def preflight(self):
        return dict(whole_context_reserved_usd='0.012',batch=dict(claims=0,max_requests=20,budget_usd='0.10',actual_reported_usd='0',unresolved=0))
    def create(self,**kwargs):
        self.calls.append(kwargs)
        content=json.dumps(self.extraction) if kwargs['max_tokens']==500 else 'Phản hồi tổng hợp của fixture kiểm hạ tầng.'
        return SimpleNamespace(choices=[SimpleNamespace(message=SimpleNamespace(content=content))])


def serve(app):
    import uvicorn
    listener=socket.socket();listener.bind(('127.0.0.1',0));listener.listen(128)
    port=listener.getsockname()[1]
    server=uvicorn.Server(uvicorn.Config(app,access_log=False,log_level='critical'))
    thread=Thread(target=lambda:server.run(sockets=[listener]),daemon=False,name='owned-target-http')
    thread.start();deadline=time.monotonic()+120
    while not server.started and thread.is_alive() and time.monotonic()<deadline:time.sleep(.1)
    if not server.started:
        server.should_exit=True;thread.join(30);listener.close()
        raise ValueError('CATALOG_TARGET_STARTUP_FAILED')
    return listener,server,thread,f'http://127.0.0.1:{port}'


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--mode',choices=('infrastructure','qwen'),required=True)
    parser.add_argument('--attempt',type=int,default=1)
    args=parser.parse_args()
    out=EVIDENCE/f'{args.mode}{args.attempt:02}.json'
    require(args.attempt>0 and not out.exists(),'EXISTING_RECEIPT_NO_OVERWRITE')
    secret=json.loads(sys.stdin.readline())
    expected={'thesis_ai_test_writer','thesis_ai_test_reader','service_token'}|({'qwen_key'} if args.mode=='qwen' else set())
    require(set(secret)==expected,'CATALOG_TEST_INPUT_INVALID')
    writer=CatalogStore(lambda:connect_local('thesis_ai_test_writer',secret['thesis_ai_test_writer']))
    reader=CatalogStore(lambda:connect_local('thesis_ai_test_reader',secret['thesis_ai_test_reader']))
    receipt=dict(recorded_utc=datetime.now(timezone.utc).isoformat(),mode=args.mode,outcome='RUNNING',turns=[],checks={})
    client=listener=server=thread=None;started=time.monotonic()
    try:
        CatalogControl(reader).verify_schema()
        pointer=CatalogControl(reader).pointer();require(pointer['active_version']==VERSION,'CATALOG_TEST_POINTER_CHANGED_INSPECT_FIRST')
        before=baseline_hash(reader.connect)
        print(json.dumps(dict(phase='OFFLINE_MODEL_LOAD',mode=args.mode)),flush=True)
        model,files=load_model();runtime=CatalogArtifacts(PROJECT/'runtime-artifacts/generations',reader,model)
        service=CatalogService(writer,runtime.build,runtime.verify)
        if args.mode=='qwen':
            from src.development_qwen import DevelopmentQwen
            client=DevelopmentQwen(secret.pop('qwen_key'),PROJECT/'runtime-artifacts/development/qwen-budget.sqlite')
            admission=client.preflight();receipt['budget_before']=admission['batch']
            require(admission['batch']['unresolved']==0 and admission['batch']['max_requests']-admission['batch']['claims']>=4,'CATALOG_TARGET_BATCH_NOT_READY')
        else:client=SyntheticQwen()
        app,target=create_target_app(service,runtime,reader,secret['service_token'],client=client)
        print(json.dumps(dict(phase='FULL_ACTIVE_PROOF_AND_HTTP_START',mode=args.mode)),flush=True)
        listener,server,thread,url=serve(app)
        import httpx
        headers={'Authorization':'Bearer '+secret['service_token'],'Content-Type':'application/json'}
        with httpx.Client(base_url=url,trust_env=False,follow_redirects=False,timeout=httpx.Timeout(95,connect=3)) as http:
            checks=receipt['checks']
            def payload(message,sid=None,version=VERSION,modes=None):
                return dict(message=message,session_id=sid,catalog_version=version,allowed_pricing_modes=modes or ['USD_DERIVED','FIXED_VND'])
            active=http.get('/internal/catalog/active',headers=headers).json()
            checks['active_proof']=active['active_version']==VERSION and active['proof']['product_count']==15714
            checks['chat_requires_service_auth']=http.post('/chat',json=payload('Test')).status_code==401
            checks['chat_browser_forbidden']=http.post('/chat',json=payload('Test'),headers={**headers,'Origin':'http://127.0.0.1:8080'}).status_code==403
            checks['extra_field_rejected']=http.post('/chat',json={**payload('Test'),'private':True},headers=headers).status_code==400
            checks['oversized_stream_rejected']=http.post('/chat',content=iter([b'x'*32768,b'x']),headers=headers).status_code==400
            checks['wrong_version_before_provider']=http.post('/chat',json=payload('Test',version=str(uuid4())),headers=headers).status_code==409
            require(all(checks.values()),'CATALOG_TARGET_PREINFERENCE_CHECK_FAILED')
            generation=target.registry.current(VERSION)
            require(generation.manifest.fx.available(reader.clock()),'CATALOG_TARGET_FX_EXPIRED_BEFORE_QWEN')
            if args.mode=='infrastructure':
                client.extraction=dict(category='cốc cà phê',price_range='0-500000',color='đen',material='sứ',style='đơn giản',brand='Ken Store')
            sid=None
            for number,message in enumerate(MESSAGES,1):
                if args.mode=='infrastructure' and number==2:client.extraction=dict(size_space='bàn làm việc')
                print(json.dumps(dict(phase='TARGET_HTTP_TURN',turn=number,provider=args.mode)),flush=True)
                before_call=time.monotonic();response=http.post('/chat',json=payload(message,sid),headers=headers)
                require(response.status_code==200,'CATALOG_TARGET_CHAT_NOT_COMPLETED_NO_RETRY')
                data=response.json();old=sid;sid=data['session_id']
                require(old is None or old==sid,'CATALOG_TARGET_CONTEXT_LOST')
                require(data['catalog_version']==VERSION and data['fx_snapshot_id']==generation.manifest.fx.id,'CATALOG_TARGET_CHAT_BINDING_MISMATCH')
                require(bool(data['reply'].strip()) and len(response.content)<=1024**2,'CATALOG_TARGET_REPLY_INVALID')
                products=data['recommended_products']
                for item in products:
                    p=generation.matching.products[item['product_id']]
                    require(eligible(p,('USD_DERIVED','FIXED_VND'),generation.manifest.fx,reader.clock()) and item['effective_price_vnd']==p.price_vnd,'CATALOG_TARGET_PRODUCT_PRICE_INVALID')
                receipt['turns'].append(dict(turn=number,action=data['action'],same_context=old is None or old==sid,slots=data['slots'],
                    actual_count=len(products),products=[{k:p.get(k) for k in ('product_id','effective_price_vnd','pricing_mode','match_type','near_reason','_similarity_score')} for p in products],
                    reply_sha256=hashlib.sha256(data['reply'].encode('utf-8')).hexdigest(),http_seconds=time.monotonic()-before_call))
            checks['two_turn_context']=target._sessions[sid][2].turn_count==2
            checks['search_and_real_candidates']=receipt['turns'][-1]['action']=='SEARCH_PRODUCTS' and len(receipt['turns'][-1]['products'])>0
            # Exact rows satisfy the budget; a near result is explicitly recorded,
            # never relabelled as exact or counted as scientific relevance.
            checks['budget_exact_or_explicit_near']=all(p['effective_price_vnd']<=500000 or p['match_type']=='near' for p in receipt['turns'][-1]['products'])
            if args.mode=='infrastructure':
                # Same SQL/index pointer, new processor RAM: it cannot resurrect
                # the source session from persisted web history.
                fresh=TargetChat(target.registry,target.source,client)
                unknown=json.loads(fresh.execute(dict(message='Tin sau mất RAM',session_id=sid,catalog_version=VERSION,modes=('USD_DERIVED','FIXED_VND'))))
                checks['new_ram_returns_new_session_id']=unknown['session_id']!=sid
                client.extraction=dict(price_range='0-1')
                near=http.post('/chat',json=payload('Ngân sách mới từ 0 đến 1 VND',sid),headers=headers)
                require(near.status_code==200,'CATALOG_TARGET_NEAR_HTTP_FAILED')
                near_products=near.json()['recommended_products']
                checks['native_near']=bool(near_products) and all(p['match_type']=='near' and 'near_reason' in p for p in near_products)
                original_clock=reader.clock
                reader.clock=lambda:datetime.now(timezone.utc)+timedelta(days=5)
                try:
                    stale=http.post('/chat',json=payload('Tin lúc FX hết hiệu lực',sid),headers=headers)
                    checks['stale_fx_returns_no_usd_even_near']=stale.status_code==200 and stale.json()['recommended_products']==[]
                finally:reader.clock=original_clock
                receipt['synthetic_provider_calls']=len(client.calls)
            require(all(checks.values()),'CATALOG_TARGET_CHECKS_FAILED')
            after_pointer=CatalogControl(reader).pointer()
            require(after_pointer==pointer,'CATALOG_TARGET_POINTER_CHANGED')
        after=baseline_hash(reader.connect);require(before==after,'CATALOG_BASELINE_SQL_CHANGED')
        receipt.update(outcome='PASS',active_version=VERSION,pointer_revision=pointer['revision'],baseline_count=before[0],baseline_full39_hash=before[1],baseline_unchanged=True,
                       model_file_count=len(files),checks=checks)
    except Exception as exc:
        receipt.update(outcome='FAIL',error_type=type(exc).__name__,safe_code=str(exc) if isinstance(exc,ValueError) and str(exc).startswith('CATALOG_') else None)
    finally:
        if server is not None:
            server.should_exit=True;thread.join(30)
            receipt['owned_server_stopped']=not thread.is_alive();listener.close()
            if thread.is_alive():receipt['outcome']='FAIL'
        if args.mode=='qwen' and client is not None:
            receipt['budget_after']=client.budget.summary();receipt['billing_calls']=client.safe_calls;receipt['provider_failures']=client.safe_failures
            client.http.close()
        receipt.update(duration_seconds=time.monotonic()-started,limits='AI-test only, read-only catalog/baseline; owned ephemeral loopback HTTP. Infrastructure provider is synthetic; qwen is the approved bounded development provider. HTTP time is not browser/server scientific latency. No web publication, private chat, labels/quality metrics or final research.')
        out.write_text(json.dumps(receipt,ensure_ascii=False,indent=2),encoding='utf-8')
        print(json.dumps(receipt,ensure_ascii=False),flush=True)
    return 0 if receipt['outcome']=='PASS' else 1


if __name__=='__main__':sys.exit(main())
