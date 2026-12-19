"""RV-03: actual source module with fake model/collection; no AI runtime claims."""
import concurrent.futures
import contextlib
import importlib.util
import io
from pathlib import Path
import sys
import threading
import time
import types
import unittest
from unittest.mock import Mock, patch
import numpy as np


class VectorInitTest(unittest.TestCase):
    def setUp(self):
        dotenv=types.ModuleType('dotenv');dotenv.load_dotenv=lambda:None
        sentence=types.ModuleType('sentence_transformers');sentence.SentenceTransformer=Mock()
        chroma=types.ModuleType('chromadb');chroma.PersistentClient=Mock()
        path=Path(__file__).resolve().parents[1]/'src/vector_search.py'
        spec=importlib.util.spec_from_file_location('rv03_actual_vector_module',path)
        self.module=importlib.util.module_from_spec(spec)
        with patch.dict(sys.modules,{'dotenv':dotenv,'sentence_transformers':sentence,'chromadb':chroma}):spec.loader.exec_module(self.module)
        self.model=Mock();self.collection=Mock()
        self.module.SentenceTransformer=Mock(return_value=self.model)
        self.module.chromadb.PersistentClient=Mock(return_value=Mock(get_collection=Mock(return_value=self.collection)))
        self.output=io.StringIO();self.capture=contextlib.redirect_stdout(self.output);self.capture.__enter__()

    def tearDown(self): self.capture.__exit__(None,None,None)

    def test_model_failure_never_publishes_partial_collection(self):
        self.module.SentenceTransformer.side_effect=RuntimeError('TEST_ONLY_PRIVATE_DETAIL')
        self.assertFalse(self.module._lazy_init())
        self.assertIsNone(self.module._model);self.assertIsNone(self.module._collection)
        self.assertFalse(self.module._lazy_init())
        self.assertNotIn('TEST_ONLY_PRIVATE_DETAIL',self.output.getvalue())

    def test_retry_after_failure_completes_both_components(self):
        self.module.SentenceTransformer.side_effect=[RuntimeError('TEST failure'),self.model]
        self.assertFalse(self.module._lazy_init());self.assertTrue(self.module._lazy_init())
        self.assertIs(self.module._model,self.model);self.assertIs(self.module._collection,self.collection)
        self.assertEqual(self.module.SentenceTransformer.call_count,2)

    def test_collection_failure_does_not_construct_or_publish_model(self):
        self.module.chromadb.PersistentClient.side_effect=RuntimeError('TEST unavailable')
        self.assertFalse(self.module._lazy_init());self.assertFalse(self.module._lazy_init())
        self.assertIsNone(self.module._model);self.assertIsNone(self.module._collection)
        self.module.SentenceTransformer.assert_not_called()

    def test_complete_pair_is_cached(self):
        self.assertTrue(self.module._lazy_init());self.assertTrue(self.module._lazy_init())
        self.module.SentenceTransformer.assert_called_once()
        self.module.chromadb.PersistentClient.assert_called_once()

    def test_stale_partial_pair_is_not_readiness(self):
        self.module._collection=self.collection;self.module._model=None
        self.module.SentenceTransformer.side_effect=RuntimeError('TEST missing model')
        self.assertFalse(self.module._lazy_init());self.assertIsNone(self.module._collection)

    def test_missing_dependency_keeps_first_k_fallback(self):
        self.module.SentenceTransformer=None
        candidates=[{'product_id':'TEST_A'},{'product_id':'TEST_B'},{'product_id':'TEST_C'}]
        self.assertEqual(self.module.semantic_rank(candidates,{'category':'TEST mugs'},top_k=2),candidates[:2])
        self.assertIsNone(self.module._model);self.assertIsNone(self.module._collection)

    def test_concurrent_first_calls_share_one_complete_pair(self):
        gate=threading.Barrier(8)
        def model_factory(*args):time.sleep(.03);return self.model
        self.module.SentenceTransformer.side_effect=model_factory
        def init():gate.wait(timeout=2);return self.module._lazy_init()
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:results=list(pool.map(lambda _:init(),range(8)))
        self.assertEqual(results,[True]*8)
        self.assertEqual(self.module.SentenceTransformer.call_count,1)
        self.assertEqual(self.module.chromadb.PersistentClient.call_count,1)

    def test_cosine_rank_and_missing_vector_policy_unchanged(self):
        self.collection.get.return_value={'ids':['TEST_A','TEST_B'],'embeddings':[[0.,1.],[1.,0.]]}
        self.model.encode.return_value=np.array([1.,0.])
        results=self.module.semantic_rank([{'product_id':'TEST_A'},{'product_id':'TEST_B'},{'product_id':'TEST_MISSING'}],{'category':'TEST mugs'},top_k=5)
        self.assertEqual([p['product_id'] for p in results],['TEST_B','TEST_A'])
        self.assertEqual([p['_similarity_score'] for p in results],[1.,0.])

    def test_encode_failure_remains_an_error_not_fake_matching(self):
        self.collection.get.return_value={'ids':['TEST_A'],'embeddings':[[1.,0.]]}
        self.model.encode.side_effect=RuntimeError('TEST encode failed')
        with self.assertRaises(RuntimeError):self.module.semantic_rank([{'product_id':'TEST_A'}],{'category':'TEST mugs'})


if __name__=='__main__':unittest.main(verbosity=2)
