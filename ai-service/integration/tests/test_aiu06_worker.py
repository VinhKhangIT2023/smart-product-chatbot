import asyncio
from copy import deepcopy
import json
from pathlib import Path
import unittest
import httpx
from aiu06.bge import BgeError
from aiu06.retrieval import MODEL,REVISION,RANK_CONFIG,code_hashes,pinned_model_digest
from aiu06.worker import create_worker_app
from aiu06.worker_client import BgeWorkerClient


def identity():
    files=json.loads((Path(__file__).parents[1]/'aiu06/bge-model-files.json').read_bytes())
    return dict(model=MODEL,revision=REVISION,config=RANK_CONFIG,code_sha256=code_hashes(),model_files_sha256=pinned_model_digest(files))


class ClientTests(unittest.TestCase):
    def setUp(self):
        self.identity=identity();self.requests=[];self.fault=None
        self.client=BgeWorkerClient('t'*43,self.identity,transport=httpx.MockTransport(self.handler));self.addCleanup(self.client.close)
    def handler(self,request):
        self.requests.append(request)
        if self.fault=='redirect':return httpx.Response(302,headers={'Location':'https://forbidden.invalid'})
        data=dict(identity=deepcopy(self.identity))
        if self.fault=='identity':data['identity']['revision']='changed'
        if request.url.path=='/ready':data['ready']=True
        else:data['scores']=[.2,.8] if self.fault!='length' else [1.]
        return httpx.Response(200,json=data)
    def test_ready_and_score_pin_identity_and_send_single_bounded_post(self):
        self.assertTrue(self.client.ready());self.assertEqual(self.client.score('mug',['A','B'],timeout=3),[.2,.8])
        self.assertEqual([request.method for request in self.requests],['GET','POST'])
        body=json.loads(self.requests[-1].content);self.assertEqual(body['timeout_ms'],3000)
        self.assertEqual(str(self.requests[-1].url),'http://127.0.0.1:8766/score')
        self.assertIsNot(self.client.identity,self.identity)
    def test_worker_identity_fault_redirect_or_bad_scores_never_retry(self):
        for fault in ('identity','redirect','length'):
            self.fault=fault;before=len(self.requests)
            with self.assertRaises(BgeError):self.client.score('mug',['A','B'],timeout=3)
            self.assertEqual(len(self.requests),before+1)
    def test_unpinned_model_or_config_refused_before_transport(self):
        altered=deepcopy(self.identity);altered['model_files_sha256']='a'*64
        with self.assertRaisesRegex(BgeError,'PIN_INVALID'):BgeWorkerClient('t'*43,altered)


class ApiTests(unittest.TestCase):
    def setUp(self):
        self.warm=True;self.calls=[]
        outer=self
        class Worker:
            def ready(self):return outer.warm
            def score(self,query,documents,*,timeout):
                if not outer.warm:raise BgeError('BGE_NOT_WARM')
                outer.calls.append((query,documents,timeout));return [.1]*len(documents)
        self.app=create_worker_app(Worker(),'t'*43,identity());self.auth={'Authorization':'Bearer '+'t'*43}
    def request(self,path,method='GET',**kwargs):
        async def run():
            async with httpx.AsyncClient(transport=httpx.ASGITransport(app=self.app),base_url='http://fixture') as client:
                return await client.request(method,path,**kwargs)
        return asyncio.run(run())
    def test_auth_origin_and_duplicate_json_rejected_before_score(self):
        self.assertEqual(self.request('/score','POST',content=b'bad').status_code,401)
        self.assertEqual(self.request('/score','POST',headers=self.auth|{'Origin':'http://fixture'},content=b'bad').status_code,403)
        raw=b'{"query":"A","query":"B","documents":["x"],"timeout_ms":1}'
        self.assertEqual(self.request('/score','POST',headers=self.auth|{'Content-Type':'application/json'},content=raw).status_code,422)
        self.assertEqual(self.calls,[])
    def test_ready_and_score_are_distinct_and_cold_worker_stays_closed(self):
        self.assertTrue(self.request('/ready',headers=self.auth).json()['ready']);self.assertEqual(self.calls,[])
        result=self.request('/score','POST',headers=self.auth,json=dict(query='mug',documents=['one'],timeout_ms=1000))
        self.assertEqual(result.json()['scores'],[.1]);self.assertEqual(len(self.calls),1)
        self.warm=False;self.assertEqual(self.request('/ready',headers=self.auth).status_code,503)
        self.assertEqual(self.request('/score','POST',headers=self.auth,json=dict(query='mug',documents=['one'],timeout_ms=1000)).status_code,503)
    def test_timeout_bool_batch_bounds_and_content_type_are_closed(self):
        for data in (dict(query='mug',documents=['x'],timeout_ms=True),dict(query='mug',documents=['x']*17,timeout_ms=40000),dict(query='mug',documents=['x']*65,timeout_ms=40001)):
            self.assertEqual(self.request('/score','POST',headers=self.auth,json=data).status_code,422)
        self.assertEqual(self.request('/score','POST',headers=self.auth,content=b'bad').status_code,415)
        self.assertEqual(self.calls,[])


if __name__=='__main__':unittest.main()
