"""Actual local Chroma with deterministic fake vectors; no model download/API."""
import json
from pathlib import Path
import unittest
from uuid import uuid4

import numpy as np
import chromadb
from chromadb.config import Settings

from src.catalog_artifacts import (
    MODEL_VERSION, artifact_path, build_artifact, product_documents, verify_artifact,
)
from src.catalog_validation import CatalogInvalid, raw_json, validate_manifest, validate_product
from tests.test_catalog_validation import NOW, manifest, product, wire


class FakeModel:
    def encode(self, texts, **kwargs):
        vectors = np.zeros((len(texts),384),dtype=np.float32)
        vectors[:,0] = 1
        return vectors


class CatalogArtifactTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(__file__).resolve().parents[2] / 'tmp/artifact-tests' / str(uuid4())
        self.version = str(uuid4())
        self.m = validate_manifest(wire(manifest(b'fixture')), NOW)
        self.p = validate_product(product(), self.m)
        self.model = FakeModel()

    def build(self):
        return build_artifact(self.root,self.version,self.m,(self.p,),self.model)

    def test_full_readback_queries_refs_and_cosine_configuration(self):
        path,proof = self.build()
        checked,queries = verify_artifact(self.root,self.version,path.name,self.m,(self.p,),self.model)
        # Wire JSON fractional values are parsed as Decimal, not binary float.
        self.assertEqual(checked,raw_json(wire(proof)))
        self.assertEqual(proof['product_index']['count'],1)
        self.assertTrue(queries['categories']['cosine_distance_checked'])
        self.assertEqual(proof['category_index']['space'],'cosine')

    def test_real_cosine_storage_roundoff_preserves_direction_and_exact_persisted_hash(self):
        class NontrivialModel:
            def encode(self,texts,**kwargs):
                vector = np.arange(1,385,dtype=np.float32)
                vector /= np.linalg.norm(vector)
                return np.tile(vector,(len(texts),1))
        model = NontrivialModel()
        path,proof = build_artifact(self.root,self.version,self.m,(self.p,),model)
        checked,_ = verify_artifact(self.root,self.version,path.name,self.m,(self.p,),model)
        self.assertEqual(checked['product_index']['sha256'],proof['product_index']['sha256'])

    def test_metadata_corruption_detected_even_when_ids_and_count_match(self):
        path,_ = self.build()
        collection = chromadb.PersistentClient(path=str(path/'products'),settings=Settings(anonymized_telemetry=False,allow_reset=False)).get_collection('products',embedding_function=None)
        meta = product_documents((self.p,))[0][2]
        meta['effective_price_vnd'] = '999'
        collection.update(ids=[self.p.id],metadatas=[meta])
        with self.assertRaisesRegex(CatalogInvalid,'METADATA'):
            verify_artifact(self.root,self.version,path.name,self.m,(self.p,),self.model)

    def test_vector_corruption_detected_with_unchanged_ids_documents_and_metadata(self):
        path,_ = self.build()
        collection = chromadb.PersistentClient(path=str(path/'products'),settings=Settings(anonymized_telemetry=False,allow_reset=False)).get_collection('products',embedding_function=None)
        vector = [0.0]*384; vector[1] = 1.0
        collection.update(ids=[self.p.id],embeddings=[vector])
        with self.assertRaisesRegex(CatalogInvalid,'HASH_MISMATCH'):
            verify_artifact(self.root,self.version,path.name,self.m,(self.p,),self.model)

    def test_generation_proof_cannot_be_borrowed_for_different_price_or_version(self):
        path,proof = self.build()
        proof['version'] = str(uuid4())
        (path/'proof.json').write_text(json.dumps(proof),encoding='utf-8')
        with self.assertRaisesRegex(CatalogInvalid,'BINDING'):
            verify_artifact(self.root,self.version,path.name,self.m,(self.p,),self.model)

    def test_reuse_rejects_different_model_before_creating_artifact(self):
        with self.assertRaisesRegex(CatalogInvalid,'REUSE_MODEL'):
            build_artifact(self.root,self.version,self.m,(self.p,),self.model,
                           baseline_product_collection=object(),baseline_model_version=MODEL_VERSION+'wrong')
        self.assertFalse(self.root.exists())

    def test_same_document_reuses_vector_with_new_price_metadata_and_changed_text_is_encoded(self):
        prior,_ = self.build()
        old = chromadb.PersistentClient(path=str(prior/'products'),settings=Settings(anonymized_telemetry=False,allow_reset=False)).get_collection('products',embedding_function=None)
        revised = product()
        revised.update(pricing_mode='FIXED_VND',effective_price_vnd=99999999999999999999,fx_snapshot_id=None)
        checked = validate_product(revised,self.m)
        version = str(uuid4())
        path,proof = build_artifact(self.root,version,self.m,(checked,),self.model,
                                   baseline_product_collection=old,baseline_model_version=MODEL_VERSION)
        self.assertEqual(proof['product_index']['reused_vectors'],1)
        self.assertEqual(proof['product_index']['encoded_vectors'],0)
        verify_artifact(self.root,version,path.name,self.m,(checked,),self.model)
        current = chromadb.PersistentClient(path=str(path/'products'),settings=Settings(anonymized_telemetry=False,allow_reset=False)).get_collection('products',embedding_function=None)
        self.assertEqual(current.get(ids=[checked.id])['metadatas'][0]['effective_price_vnd'],'99999999999999999999')
        revised['attributes']['embedding_text'] = 'Changed document for the next revision'
        changed = validate_product(revised,self.m)
        next_version = str(uuid4())
        next_path,next_proof = build_artifact(self.root,next_version,self.m,(changed,),self.model,
                                             baseline_product_collection=old,baseline_model_version=MODEL_VERSION)
        self.assertEqual(next_proof['product_index']['encoded_vectors'],1)
        self.assertEqual(next_proof['product_index']['reused_vectors'],0)
        verify_artifact(self.root,next_version,next_path.name,self.m,(changed,),self.model)

    def test_20_digit_vnd_metadata_remains_exact_text(self):
        p = product()
        p.update(pricing_mode='FIXED_VND',effective_price_vnd=99999999999999999999,fx_snapshot_id=None)
        checked = validate_product(p,self.m)
        meta = product_documents((checked,))[0][2]
        self.assertEqual(meta['effective_price_vnd'],'99999999999999999999')
        self.assertIsInstance(meta['effective_price_vnd'],str)

    def test_arbitrary_paths_and_non_uuid_refs_rejected(self):
        for version,attempt in [('../escape',str(uuid4())),(self.version,'../../escape')]:
            with self.assertRaises(CatalogInvalid): artifact_path(self.root,version,attempt)


if __name__ == '__main__': unittest.main()
