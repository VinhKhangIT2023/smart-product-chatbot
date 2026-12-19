"""Serialization compatibility for one immutable, verified pre-dialogue catalog."""
from copy import deepcopy
import json
from pathlib import Path
import unittest

from aiu04.protocol import encode_result
from aiu04.verifier import ParseError
import test_aiu04_engine as fixture

PRODUCT = Path(__file__).resolve().parents[3]
WEB = PRODUCT/'web-platform'
AI = PRODUCT/'ai-service'


class RetainedArtifactTests(unittest.TestCase):
    def setUp(self):
        self.f = fixture.EngineTests()
        self.f.setUp(); self.addCleanup(self.f.doCleanups)
        self.parent = json.loads((WEB/'src/main/resources/aiu06-serial-dialogue-parent.json').read_bytes())
        base = json.loads((WEB/'src/main/resources/aiu03-retrieval-config.json').read_bytes())
        self.result = self.f.search()
        self.result['trace'].update(engine_version='aiu06-bge-serial-v1', ranking_mode='hybrid_bge',
            layer='SYNTHETIC_PROVIDER_BGE', artifact_identity=dict(
                artifact_ref=self.parent['ref'], proof_sha256=self.parent['proof_sha256'],
                retrieval_config=base['config'], retrieval_code=base['code_sha256'],
                model_files=base['model_files_sha256'], base_retrieval_proof_sha256='0'*64,
                reranker=self.parent['identity']))

    def test_existing_verified_catalog_can_serialize_after_dialogue_code_change(self):
        self.assertTrue(encode_result(self.result))

    def test_prior_identity_requires_exact_artifact_and_proof(self):
        for key, value in (('artifact_ref', self.parent['ref']+'-other'), ('proof_sha256', '0'*64)):
            with self.subTest(key=key):
                result = deepcopy(self.result); result['trace']['artifact_identity'][key] = value
                with self.assertRaisesRegex(ParseError, 'ARTIFACT_BGE_PIN_INVALID'):
                    encode_result(result)
        result = deepcopy(self.result)
        result['trace']['artifact_identity']['reranker']['revision'] = 'unverified'
        with self.assertRaisesRegex(ParseError, 'ARTIFACT_BGE_PIN_INVALID'):
            encode_result(result)

    def test_python_and_web_retain_exactly_the_same_parent(self):
        self.assertEqual(json.loads((AI/'integration/aiu04/dialogue-parent.json').read_bytes()), self.parent)


if __name__ == '__main__':
    unittest.main()
