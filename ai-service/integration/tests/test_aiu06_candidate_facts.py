import importlib.util
from pathlib import Path
from types import SimpleNamespace
import unittest
from src.catalog_validation import CatalogInvalid
from aiu03.query import GenerationQuery

spec=importlib.util.spec_from_file_location('aiu06_entry_facts',Path(__file__).parents[2]/'scripts/aiu06_engine_serve.py')
entry=importlib.util.module_from_spec(spec);spec.loader.exec_module(entry)

class CandidateFactsTests(unittest.TestCase):
    def test_full_category_preserves_ids_and_eligibility_with_bounded_original_calls(self):
        calls=[]
        def details(ids,modes):
            self.assertLessEqual(len(ids),100);self.assertEqual(modes,['USD_DERIVED'])
            calls.append(list(ids));return [dict(product_id=i) for i in ids if i!='blocked']
        query=SimpleNamespace(version='v',products={},details=details)
        ids=[str(i) for i in range(1222)]+['blocked']
        wrapper=entry.CandidateFacts(query);rows=wrapper.details(ids,['USD_DERIVED'])
        self.assertEqual([r['product_id'] for r in rows],ids[:-1])
        self.assertEqual([i for batch in calls for i in batch],ids)
        self.assertEqual(len(calls),13);self.assertIs(wrapper.products,query.products)

    def test_empty_still_validates_modes_and_invalid_input_never_calls_delegate(self):
        def details(ids,modes):raise ValueError('modes checked')
        wrapper=entry.CandidateFacts(SimpleNamespace(version='v',products={},details=details))
        with self.assertRaisesRegex(ValueError,'modes checked'):wrapper.details([],[])
        for ids in ('not a list',[1],['x']*20001):
            with self.subTest(ids_type=type(ids).__name__),self.assertRaises(CatalogInvalid):wrapper.details(ids,['FIXED_VND'])

    def test_original_public_details_still_rejects_101_ids(self):
        query=GenerationQuery.__new__(GenerationQuery)
        with self.assertRaises(CatalogInvalid):query.details(['x']*101,['FIXED_VND'])

if __name__=='__main__':unittest.main()
