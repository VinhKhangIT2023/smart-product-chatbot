from datetime import timedelta
from unittest.mock import Mock
import unittest
from uuid import uuid4

import numpy as np

from src.catalog_matching import GenerationMatching
from src.catalog_query import candidate
from src.catalog_validation import CatalogInvalid, validate_manifest, validate_product
from tests.test_catalog_validation import NOW, manifest, product, wire


class CatalogMatchingTests(unittest.TestCase):
    def matching(self, *, label='Coffee Mugs', fixed=False, disabled=False, now=NOW):
        m = manifest(b'fixture')
        m['taxonomy'][0].update(name=label,leaf_label=label,normalized_path=label)
        checked = validate_manifest(wire(m),NOW)
        raw = product()
        raw['attributes'].update(leaf_category=label,category_path=label)
        if fixed: raw.update(pricing_mode='FIXED_VND',effective_price_vnd=25000,fx_snapshot_id=None)
        if disabled: raw['sellable']=False
        p = validate_product(raw,checked)
        model=Mock()
        vector=np.zeros(384);vector[0]=1
        model.encode.return_value=vector
        product_index=Mock()
        product_index.get.return_value=dict(ids=[p.id],embeddings=[vector])
        category_index=Mock()
        category_index.query.return_value=dict(metadatas=[[dict(leaf_label=label)]],distances=[[.1]])
        bound=GenerationMatching(str(uuid4()),checked,[p],model,product_index,category_index,lambda:now)
        return bound,p

    def test_category_cache_cannot_cross_generations_and_returned_list_is_copy(self):
        first,_=self.matching(label='Coffee Mugs')
        second,_=self.matching(label='Tea Cups')
        a=first.resolve_categories('synthetic category')
        self.assertEqual(a,['Coffee Mugs']);a.append('mutated')
        self.assertEqual(first.resolve_categories('synthetic category'),['Coffee Mugs'])
        self.assertEqual(second.resolve_categories('synthetic category'),['Tea Cups'])
        self.assertEqual(first.category_index.query.call_count,1)
        self.assertEqual(second.category_index.query.call_count,1)

    def test_rank_keeps_source_four_decimal_cosine_score_without_mutating_candidates(self):
        bound,p=self.matching()
        raw=candidate(p)
        result=bound.rank([raw],dict(free_text='cốc'),['USD_DERIVED'])
        self.assertEqual(result[0]['_similarity_score'],1.0)
        self.assertNotIn('_similarity_score',raw)

    def test_near_candidates_cannot_relax_fixed_mode_disabled_or_expired_fx(self):
        for changes,modes in [({},['FIXED_VND']),({'disabled':True},['USD_DERIVED']),
                              ({'now':NOW+timedelta(days=3)},['USD_DERIVED','FIXED_VND'])]:
            bound,p=self.matching(**changes)
            c=candidate(p);c['match_type']='near'
            self.assertEqual(bound.rank([c],dict(free_text='cốc'),modes),[])
            bound.product_index.get.assert_not_called()
        bound,p=self.matching(fixed=True,now=NOW+timedelta(days=3))
        self.assertEqual(len(bound.rank([candidate(p)],dict(free_text='cốc'),['FIXED_VND'])),1)

    def test_foreign_candidate_or_missing_vector_fails_without_first_k_fallback(self):
        bound,p=self.matching()
        with self.assertRaisesRegex(CatalogInvalid,'OUTSIDE_GENERATION'):
            bound.rank([dict(product_id='foreign')],dict(free_text='cốc'),['USD_DERIVED'])
        bound.product_index.get.return_value=dict(ids=[],embeddings=[])
        with self.assertRaisesRegex(CatalogInvalid,'ID_MISSING'):
            bound.rank([candidate(p)],dict(free_text='cốc'),['USD_DERIVED'])

    def test_empty_query_keeps_source_fallback_after_technical_eligibility(self):
        bound,p=self.matching(fixed=True)
        raw=candidate(p)
        self.assertEqual(bound.rank([raw],{},['FIXED_VND']),[raw])
        bound.product_index.get.assert_not_called()

    def test_duplicate_leaf_labels_do_not_consume_top_n_unique_label_positions(self):
        bound,_=self.matching()
        bound.leaf_labels={'A','B','C'};bound.category_membership_count=4
        bound.category_index.query.return_value=dict(metadatas=[[dict(leaf_label=l) for l in ('A','A','B','C')]],distances=[[.1,.1,.2,.3]])
        self.assertEqual(bound.resolve_categories('synthetic',top_n=2),['A','B'])


if __name__=='__main__':unittest.main()
