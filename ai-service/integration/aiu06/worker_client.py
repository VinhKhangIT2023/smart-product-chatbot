"""Strict one-request loopback scorer. Never starts a worker or retries POST."""
from copy import deepcopy
import math
import time
import httpx
from .bge import BgeError,validate_input
from .retrieval import RANK_CONFIG,MODEL,REVISION,code_hashes,pinned_model_digest


class BgeWorkerClient:
    def __init__(self,token,identity,*,transport=None):
        if not isinstance(token,str) or not token or '\r' in token or '\n' in token:raise BgeError('BGE_AUTH_INVALID')
        from pathlib import Path
        import json
        files=json.loads((Path(__file__).parent/'bge-model-files.json').read_bytes())
        expected=dict(model=MODEL,revision=REVISION,config=RANK_CONFIG,code_sha256=code_hashes(),model_files_sha256=pinned_model_digest(files))
        if identity!=expected:
            raise BgeError('BGE_WORKER_PIN_INVALID')
        self.identity=deepcopy(identity)
        self.http=httpx.Client(transport=transport,verify=True,trust_env=False,follow_redirects=False,
            headers={'Authorization':'Bearer '+token},timeout=httpx.Timeout(3,connect=3))

    def _request(self,path,body,timeout):
        began=time.monotonic();deadline=began+timeout
        with self.http.stream('GET' if body is None else 'POST','http://127.0.0.1:8766'+path,json=body,
                timeout=httpx.Timeout(timeout,connect=min(3,timeout))) as response:
            if response.status_code!=200:raise BgeError('BGE_WORKER_UNAVAILABLE')
            if response.headers.get('content-type','').split(';')[0].strip().lower()!='application/json':raise BgeError('BGE_RESPONSE_TYPE')
            raw=bytearray()
            for chunk in response.iter_bytes():
                if len(raw)+len(chunk)>16384:raise BgeError('BGE_RESPONSE_BOUND')
                raw.extend(chunk)
                if time.monotonic()>=deadline:raise BgeError('BGE_SCORE_DEADLINE')
        from aiu04.verifier import strict_json
        value=strict_json(bytes(raw).decode('utf-8',errors='strict'),limit=16384)
        if not isinstance(value,dict) or value.get('identity')!=self.identity:raise BgeError('BGE_WORKER_IDENTITY_CHANGED')
        if time.monotonic()>=deadline:raise BgeError('BGE_SCORE_DEADLINE')
        return value

    def ready(self):
        try:
            result=self._request('/ready',None,3)
            return set(result)=={'ready','identity'} and result['ready'] is True
        except Exception:return False

    def score(self,query,documents,*,timeout):
        validate_input(query,documents,timeout)
        result=self._request('/score',dict(query=query,documents=documents,timeout_ms=max(1,int(min(40,timeout)*1000))),min(40,timeout))
        values=result.get('scores')
        if set(result)!={'identity','scores'} or not isinstance(values,list) or len(values)!=len(documents) or any(type(v) not in (int,float) or not math.isfinite(v) for v in values):
            raise BgeError('BGE_SCORE_INVALID')
        return values

    def close(self):self.http.close()
