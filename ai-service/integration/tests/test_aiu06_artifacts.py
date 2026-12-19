"""Real v3 serializer regression for the frozen CPU numeric diagnostics."""
import hashlib
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from aiu06.retrieval import BgeArtifacts
from src.catalog_validation import raw_json

VERSION='132633b8-f4b4-43a3-9c22-88ebb4497117'
ATTEMPT='9624e9f9-1bfc-4896-8ae1-ef2e0835e3c4'

class SerializationTests(unittest.TestCase):
    def test_v2_float_diagnostics_survive_v3_with_frozen_bytes_and_money_types(self):
        with tempfile.TemporaryDirectory() as root:
            path=Path(root)/VERSION/ATTEMPT;path.mkdir(parents=True)
            body=json.dumps(dict(proof_schema_version='catalog-proof-v2',product_index=dict(
                input_vector_max_abs_tolerance=2e-7,input_vector_min_cosine=1-1e-12),
                pricing=dict(effective_price_vnd=12345,source_price_usd='0.478380')),
                sort_keys=True,separators=(',',':'),allow_nan=False).encode()
            (path/'retrieval-proof.json').write_bytes(body)
            profiles=[dict(product_id='A',text='Title: mug')]
            (path/'profiles.json').write_text(json.dumps(profiles),encoding='utf-8')
            def verify_base(version,attempt,actual):
                self.assertEqual(actual,body)
                self.assertEqual((path/'retrieval-proof.json').read_bytes(),body)
                return profiles,None,None
            base=SimpleNamespace(root=Path(root),build=lambda *a:body,verify=verify_base)
            worker=SimpleNamespace(ready=lambda:True,score=lambda *a,**k:[0.125])
            files=json.loads((Path(__file__).parents[1]/'aiu06/bge-model-files.json').read_bytes())
            artifacts=BgeArtifacts(base,worker,files,lambda:files)
            result=artifacts.build(VERSION,ATTEMPT,None,None)
            actual=raw_json(result);expected=raw_json(body)
            self.assertEqual(actual['product_index'],expected['product_index'])
            self.assertEqual(actual['pricing'],expected['pricing'])
            self.assertEqual(actual['base_retrieval_proof_sha256'],hashlib.sha256(body).hexdigest())
            self.assertEqual(actual['reranker']['query']['scores'],['0.125'])
            self.assertEqual((path/'retrieval-proof.json').read_bytes(),body)
            self.assertIn(b'2e-07',result)
            artifacts.verify(VERSION,ATTEMPT,result)

if __name__=='__main__':unittest.main()
