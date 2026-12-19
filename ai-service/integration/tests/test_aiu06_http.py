import hashlib
import json
from pathlib import Path
from unittest.mock import patch
from types import SimpleNamespace
import unittest
from aiu03.retrieval import CONFIG, code_hashes as base_hashes
from aiu04.engine import Engine,engine_sha
from aiu04.guard import FakeReply
from aiu04.http import create_app
from aiu06.retrieval import BgeRanker,MODEL,REVISION,RANK_CONFIG,code_hashes,pinned_model_digest
import test_aiu04_http as old
import test_aiu04_engine as engine_fixture


class BgeHttpTests(unittest.TestCase):
    def setUp(self):
        self.f=old.HttpTests();self.f.setUp();self.addCleanup(self.f.doCleanups)
        self.calls=[];self.warm=True
        worker=SimpleNamespace(ready=lambda:self.warm,score=self.score)
        q=self.f.q;attempt='20000000-0000-4000-8000-000000000001';root=Path(self.f.temp.name)
        directory=root/q.version/attempt;directory.mkdir(parents=True);(directory/'retrieval-proof.json').write_bytes(b'{}')
        base=engine_fixture.Ranker(q);base.identity=dict(artifact_ref=f'catalog:{q.version}/{attempt}/compact',proof_sha256='a'*64,
            retrieval_config=CONFIG,retrieval_code=base_hashes(),model_files='b'*64)
        files=json.loads((Path(__file__).parents[1]/'aiu06/bge-model-files.json').read_text(encoding='utf-8'))
        identity=dict(ref=f'catalog:{q.version}/{attempt}/reranker',model=MODEL,revision=REVISION,config=RANK_CONFIG,
            code_sha256=code_hashes(),model_files_sha256=pinned_model_digest(files))
        artifacts=SimpleNamespace(base=SimpleNamespace(root=root),worker=worker,verify=lambda *args:None)
        with patch('aiu06.retrieval.VerifiedRanker',return_value=base):
            self.f.rank=BgeRanker(q,artifacts,attempt,json.dumps(dict(reranker=identity,base_retrieval_proof_sha256=hashlib.sha256(b'{}').hexdigest())).encode())
        self.app()

    def score(self,query,documents,*,timeout):
        self.calls.append((query,documents,timeout));return [float(i) for i in range(len(documents))]

    def app(self,composition='BGE_SYNTHETIC'):
        f=self.f
        f.app=create_app(token='t'*43,store=f.store,engine_epoch='fixture-engine',config_epoch='fixture-config',
            engine_factory=lambda binding:Engine(store=f.store,query=f.q,ranker=f.rank,budget=f.budget,client=f.client,binding=binding,catalog_fence=lambda _:True),
            composition=composition,bge_ready=lambda:self.warm,local_admission=lambda:dict(available=True,code='READY'),
            catalog_status=lambda:dict(engine_version='aiu06-bge-v1',engine_sha256=engine_sha(),catalog_version=f.q.version,
                ai_revision=6,fx_snapshot_id=None,artifact_identity=f.rank.identity,allowed_pricing_modes=['FIXED_VND']))

    def test_http_engine_retrieval_worker_score_audit_and_bge_provenance(self):
        f=self.f;sid=f.session()
        f.client.replies=[FakeReply('{"category":"mug"}'),engine_fixture.audit(f.q.details([old.fixture.ADMIN],['FIXED_VND']))]
        response=f.request('/chat',body=f.turn(sid));self.assertEqual(response.status_code,200)
        result=response.json();self.assertEqual(len(self.calls),1)
        self.assertEqual(result['trace']['ranking_mode'],'hybrid_bge');self.assertEqual(result['trace']['layer'],'SYNTHETIC_PROVIDER_BGE')
        self.assertEqual(result['trace']['engine_version'],'aiu06-bge-v1');self.assertNotIn('RERANKER_OFF_CPU_CHECKPOINT',result['warnings'])
        self.assertEqual(result['recommended_products'][0]['effective_price_vnd'],25000)
        self.assertEqual(len(f.client.calls),2)

    def test_cold_worker_blocks_admission_and_bootstrap_without_model_autoload(self):
        self.warm=False
        result=self.f.request('/chat/admission',method='GET').json();self.assertFalse(result['available']);self.assertEqual(result['code'],'BGE_NOT_WARM')
        self.assertEqual(self.f.request('/chat/sessions',body=self.f.base()).status_code,422)
        self.assertEqual(self.calls,[]);self.assertFalse(self.f.client.calls)

    def test_cpu_metadata_cannot_mask_bge_ranker_and_live_composition_is_closed(self):
        self.app('CPU_SYNTHETIC')
        response=self.f.request('/chat/sessions',body=self.f.base());self.assertEqual(response.json()['error_code'],'RANKER_COMPOSITION_MISMATCH')
        with self.assertRaisesRegex(ValueError,'AUTHORIZATION_NOT_IMPLEMENTED'):self.app('BGE_GUARDED')
        self.assertFalse(self.f.client.calls)


if __name__=='__main__':unittest.main()
