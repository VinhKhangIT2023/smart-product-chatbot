"""Local frozen-file fixture for the exact accepted parent in R14 maintenance."""
import importlib.util
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import Mock,patch
from src.catalog_artifacts import artifact_path

AI=Path(__file__).parents[2]
VERSION='132633b8-f4b4-43a3-9c22-88ebb4497117'
ATTEMPT='8f6c5ed7-d6bb-4a71-8c1d-128e7f901073'


class HistoricalCatalogTests(unittest.TestCase):
    def setUp(self):
        spec=importlib.util.spec_from_file_location('catalog_reader_fixture',AI/'scripts/aiu06_catalog_serve.py')
        self.entry=importlib.util.module_from_spec(spec);spec.loader.exec_module(self.entry)
        self.body=(artifact_path(AI/'tmp/aiu-staging/aiu03/artifacts',VERSION,ATTEMPT)/'retrieval-proof-v3.json').read_bytes()
        self.base=SimpleNamespace(root='fixture',store='fixture',model='fixture',model_files='fixture')
        self.artifacts=SimpleNamespace(base=self.base,verify=Mock(return_value='full-current-verifier'))

    def test_exact_retained_bytes_still_require_the_independent_base_verifier(self):
        with patch('aiu06.retrieval._BuildCacheArtifacts') as cache:
            cache.return_value.verify.return_value='verified-historical-base'
            self.assertEqual(self.entry.verify_catalog_generation(self.artifacts,VERSION,ATTEMPT,self.body),'verified-historical-base')
            cache.assert_called_once_with('fixture','fixture','fixture','fixture',workspace_root=self.entry.STAGE/'v')
            cache.return_value.verify.assert_called_once_with(VERSION,ATTEMPT,self.body)
            self.artifacts.verify.assert_not_called()

    def test_tampered_body_wrong_generation_or_attempt_use_full_current_verifier(self):
        with patch('aiu06.retrieval._BuildCacheArtifacts') as cache:
            for version,attempt,body in [(VERSION,ATTEMPT,self.body+b' '),('other',ATTEMPT,self.body),(VERSION,'other',self.body)]:
                self.assertEqual(self.entry.verify_catalog_generation(self.artifacts,version,attempt,body),'full-current-verifier')
            cache.assert_not_called();self.assertEqual(self.artifacts.verify.call_count,3)

    def test_rollback_only_never_accepts_other_proof_or_prepare_chat_routes(self):
        from aiu04.retrieval import RetrievalError
        with self.assertRaisesRegex(RetrievalError,'ROLLBACK_ONLY_PROOF_SCOPE'):
            self.entry.verify_retained_parent(self.base,VERSION,ATTEMPT,self.body+b' ')
        base='/internal/catalog/generations/'+VERSION
        for method,path in [('GET',base),('GET','/internal/catalog/active'),('POST',base+'/activate')]:self.assertTrue(self.entry.rollback_route_allowed(method,path))
        for method,path in [('POST',base+'/prepare'),('POST','/chat/turns'),('GET','/chat/capabilities'),('POST','/internal/catalog/generations/other/activate')]:self.assertFalse(self.entry.rollback_route_allowed(method,path))
