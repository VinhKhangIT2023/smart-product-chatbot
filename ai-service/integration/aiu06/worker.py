"""Loopback BGE API around an explicitly loaded/warmed worker. No autostart."""
import hmac
import json
import re
from fastapi import FastAPI,Request
from fastapi.responses import Response
from starlette.concurrency import run_in_threadpool
from aiu04.verifier import strict_json
from .bge import BgeError,validate_input


def create_worker_app(worker,token,identity):
    if not isinstance(token,str) or not re.fullmatch('[A-Za-z0-9_-]{43,128}',token):raise ValueError('BGE_SERVICE_TOKEN_INVALID')
    expected=('Bearer '+token).encode('ascii')
    app=FastAPI(docs_url=None,redoc_url=None,openapi_url=None)
    def response(value,status=200):return Response(json.dumps(value,allow_nan=False).encode(),status_code=status,
        media_type='application/json',headers={'Cache-Control':'no-store'})
    @app.middleware('http')
    async def auth(request,next):
        values=[value for key,value in request.scope['headers'] if key.lower()==b'authorization']
        if len(values)!=1 or not hmac.compare_digest(values[0],expected):return response(dict(code='AUTHENTICATION_REQUIRED'),401)
        if any(key.lower()==b'origin' for key,_ in request.scope['headers']):return response(dict(code='BROWSER_CALL_FORBIDDEN'),403)
        try:return await next(request)
        except BgeError as exc:return response(dict(code=str(exc)),503)
        except Exception:return response(dict(code='BGE_WORKER_UNAVAILABLE'),503)
    @app.get('/ready')
    def ready():return response(dict(ready=worker.ready(),identity=identity),200 if worker.ready() else 503)
    @app.post('/score')
    async def score(request:Request):
        if request.headers.get('content-type','').split(';')[0].strip().lower()!='application/json':return response(dict(code='CONTENT_TYPE_INVALID'),415)
        lengths=[value for key,value in request.scope['headers'] if key.lower()==b'content-length']
        if len(lengths)>1 or lengths and (not lengths[0].isdigit() or int(lengths[0])>2*1024*1024):return response(dict(code='BODY_BOUND'),413)
        raw=bytearray()
        async for chunk in request.stream():
            if len(raw)+len(chunk)>2*1024*1024:return response(dict(code='BODY_BOUND'),413)
            raw.extend(chunk)
        try:
            value=strict_json(bytes(raw).decode('utf-8',errors='strict'),limit=2*1024*1024)
            if not isinstance(value,dict) or set(value)!={'query','documents','timeout_ms'} or type(value['timeout_ms']) is not int or not 1<=value['timeout_ms']<=40000:
                return response(dict(code='BGE_REQUEST_INVALID'),422)
            validate_input(value['query'],value['documents'],value['timeout_ms']/1000)
        except Exception:return response(dict(code='BGE_REQUEST_INVALID'),422)
        values=await run_in_threadpool(worker.score,value['query'],value['documents'],timeout=value['timeout_ms']/1000)
        return response(dict(identity=identity,scores=values))
    return app
