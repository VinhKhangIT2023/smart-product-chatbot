from copy import deepcopy
import hashlib
import json
from pathlib import Path
from types import SimpleNamespace
import tempfile
import time
import unittest
from unittest.mock import patch
from aiu03.retrieval import CONFIG, code_hashes as base_code_hashes
from aiu04.retrieval import RetrievalError
from aiu06.retrieval import BgeRanker, VersionedCompactArtifacts, MODEL, REVISION, RANK_CONFIG, code_hashes, pinned_model_digest

VERSION='10000000-0000-4000-8000-000000000001'
ATTEMPT='20000000-0000-4000-8000-000000000001'


class Query:
    version=VERSION
    def __init__(self,rows): self.rows=deepcopy(rows)
    def details(self,ids,modes): return [deepcopy(row) for row in self.rows if row['product_id'] in ids]


class Worker:
    def __init__(self): self.calls=[];self.values=[1.,4.,4.];self.is_ready=True;self.change=lambda:None
    def ready(self): return self.is_ready
    def score(self,query,documents,*,timeout):
        self.calls.append(dict(query=query,documents=documents,timeout=timeout));self.change();return self.values


class BgeRankingTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.rows=[dict(product_id=pid,title=pid,leaf_category='mug',effective_price_vnd=25000,catalog_version=VERSION,content_revision=1) for pid in ('B','A','C')]
        self.query=Query(self.rows);self.worker=Worker();self.base_calls=[]
        def base(rows,modes,text,**kwargs): self.base_calls.append(kwargs);return deepcopy(self.rows)
        base.identity=dict(artifact_ref=f'catalog:{VERSION}/{ATTEMPT}/compact',proof_sha256='a'*64,
            retrieval_config=CONFIG,retrieval_code=base_code_hashes(),model_files='b'*64)
        path=Path(self.temp.name)/VERSION/ATTEMPT;path.mkdir(parents=True)
        (path/'retrieval-proof.json').write_bytes(b'{}')
        self.checked=[]
        artifacts=SimpleNamespace(base=SimpleNamespace(root=Path(self.temp.name)),worker=self.worker,
            verify=lambda *args:self.checked.append(args))
        model_files=json.loads((Path(__file__).parents[1]/'aiu06/bge-model-files.json').read_text())
        self.proof=dict(reranker=dict(ref=f'catalog:{VERSION}/{ATTEMPT}/reranker',model=MODEL,revision=REVISION,
            model_files_sha256=pinned_model_digest(model_files),code_sha256=code_hashes(),config=RANK_CONFIG),
            base_retrieval_proof_sha256=hashlib.sha256(b'{}').hexdigest())
        with patch('aiu06.retrieval.VerifiedRanker',return_value=base):
            self.rank=BgeRanker(self.query,artifacts,ATTEMPT,json.dumps(self.proof).encode())

    def run_rank(self,top_k=2): return self.rank(self.rows,['FIXED_VND'],'mug',deadline=time.monotonic()+5,top_k=top_k)

    def test_approved_laptop16_pipeline_calls_score_after_rrf_then_topk_ties_id(self):
        rows=self.run_rank()
        self.assertEqual(self.base_calls[0]['top_k'],16)
        self.assertEqual([row['product_id'] for row in rows],['A','C'])
        self.assertEqual(len(self.worker.calls),1);self.assertLessEqual(self.worker.calls[0]['timeout'],5)
        self.assertIn('Title: B',self.worker.calls[0]['documents'][0])
        self.assertEqual(rows[0]['_ranking_mode'],'hybrid_bge')
        self.assertGreaterEqual(len(self.checked),2)

    def test_not_ready_and_invalid_scores_fail_without_base_fallback(self):
        self.worker.is_ready=False
        with self.assertRaisesRegex(RetrievalError,'NOT_READY'): self.run_rank()
        self.assertEqual(self.worker.calls,[])
        self.worker.is_ready=True
        for values in ([1.], [1.,float('nan'),2.], [True,1.,2.], [1.,float('inf'),2.]):
            self.worker.values=values
            with self.subTest(values=values),self.assertRaisesRegex(RetrievalError,'RESULT_INVALID'): self.run_rank()

    def test_facts_or_eligibility_change_during_score_rejects(self):
        self.worker.change=lambda:self.query.rows[0].update(effective_price_vnd=27000)
        with self.assertRaisesRegex(RetrievalError,'FACTS_CHANGED'): self.run_rank()
        self.query.rows=deepcopy(self.rows);self.worker.change=lambda:self.query.rows.pop()
        with self.assertRaisesRegex(RetrievalError,'FACTS_CHANGED'): self.run_rank()

    def test_ids_outside_candidates_and_duplicate_base_rows_reject_before_score(self):
        for rows in (self.rows+[dict(self.rows[0],product_id='OUTSIDE')],[self.rows[0]]*2):
            self.rank.base=lambda *args,**kwargs:rows
            with self.assertRaisesRegex(RetrievalError,'CANDIDATE_ID'): self.run_rank()
        self.assertEqual(self.worker.calls,[])

    def test_deadline_and_topk_bounds_prevent_score(self):
        with self.assertRaisesRegex(RetrievalError,'DEADLINE'):
            self.rank(self.rows,['FIXED_VND'],'mug',deadline=time.monotonic()-1)
        for value in (True,0,13):
            with self.assertRaisesRegex(RetrievalError,'TOP_K'): self.run_rank(value)
        self.assertEqual(self.worker.calls,[])

    def test_late_score_discarded(self):
        self.rank.clock=lambda:1
        self.worker.change=lambda:setattr(self.rank,'clock',lambda:100)
        # score receives the original clock callback, so the final fence must
        # independently enforce the absolute request deadline too.
        with self.assertRaisesRegex(RetrievalError,'DEADLINE'):
            self.rank(self.rows,['FIXED_VND'],'mug',deadline=10)

    def test_any_model_file_drift_is_rejected_not_only_weight_hash(self):
        files=json.loads((Path(__file__).parents[1]/'aiu06/bge-model-files.json').read_text())
        files['tokenizer_config.json']['sha256']='c'*64
        with self.assertRaisesRegex(RetrievalError,'PIN_MISMATCH'): pinned_model_digest(files)

    def test_base_cannot_expand_pinned_sixteen_candidate_window(self):
        rows=[dict(self.rows[0],product_id='ITEM'+str(i)) for i in range(17)]
        self.query.rows=rows;self.rank.base=lambda *args,**kwargs:rows
        with self.assertRaisesRegex(RetrievalError,'CANDIDATE_ID'):
            self.rank(rows,['FIXED_VND'],'mug',deadline=time.monotonic()+5)
        self.assertEqual(self.worker.calls,[])


class VersionedBaseTests(unittest.TestCase):
    def test_v3_reuse_goes_through_bge_verifier_and_v2_uses_original_cpu_verifier(self):
        base=VersionedCompactArtifacts('unused',None,None,None)
        v3=b'{"proof_schema_version":"catalog-proof-v3"}';v2=b'{"proof_schema_version":"catalog-proof-v2"}'
        with self.assertRaisesRegex(RetrievalError,'VERIFIER_NOT_BOUND'):base.verify(VERSION,ATTEMPT,v3)
        seen=[];base.bind_v3(lambda *args:seen.append(args) or 'v3-full-verified')
        self.assertEqual(base.verify(VERSION,ATTEMPT,v3),'v3-full-verified');self.assertEqual(seen,[(VERSION,ATTEMPT,v3)])
        with patch('aiu06.retrieval.CompactArtifacts.verify',return_value='v2-full-verified') as original:
            self.assertEqual(base.verify(VERSION,ATTEMPT,v2),'v2-full-verified');original.assert_called_once_with(VERSION,ATTEMPT,v2)
        with self.assertRaisesRegex(RetrievalError,'ALREADY_BOUND'):base.bind_v3(lambda *a:None)


class BuildCacheTests(unittest.TestCase):
    def test_historical_reranker_does_not_bypass_independent_base_validation(self):
        from aiu06.retrieval import _BuildCacheArtifacts
        from src.catalog_artifacts import artifact_path
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);path=artifact_path(root,VERSION,ATTEMPT);path.mkdir(parents=True)
            base=b'{"proof_schema_version":"catalog-proof-v2"}'
            proof=json.dumps(dict(proof_schema_version='catalog-proof-v3',base_retrieval_proof_sha256=hashlib.sha256(base).hexdigest(),reranker=dict(code_sha256='historical'))).encode()
            (path/'retrieval-proof.json').write_bytes(base);(path/'retrieval-proof-v3.json').write_bytes(proof)
            cache=_BuildCacheArtifacts(root,None,None,None)
            with patch('aiu06.retrieval.CompactArtifacts.verify',return_value='independently-verified') as verify:
                self.assertEqual(cache.verify(VERSION,ATTEMPT,proof),'independently-verified')
                verify.assert_called_once_with(VERSION,ATTEMPT,base)
            (path/'retrieval-proof.json').write_bytes(base+b' ')
            with patch('aiu06.retrieval.CompactArtifacts.verify') as verify:
                with self.assertRaisesRegex(RetrievalError,'CACHE_BASE_BINDING'):cache.verify(VERSION,ATTEMPT,proof)
                verify.assert_not_called()
            with self.assertRaisesRegex(RetrievalError,'CACHE_PROOF_FILE_CHANGED'):cache.verify(VERSION,ATTEMPT,proof+b' ')

    def test_normal_runtime_reader_does_not_use_build_cache(self):
        base=VersionedCompactArtifacts('unused',None,None,None)
        with patch('aiu06.retrieval._BuildCacheArtifacts') as cache:
            with self.assertRaisesRegex(RetrievalError,'VERIFIER_NOT_BOUND'):
                base.verify(VERSION,ATTEMPT,b'{"proof_schema_version":"catalog-proof-v3"}')
            cache.assert_not_called()


if __name__=='__main__': unittest.main()
