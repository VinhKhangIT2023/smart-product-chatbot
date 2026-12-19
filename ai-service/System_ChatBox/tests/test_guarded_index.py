from decimal import Decimal
from pathlib import Path
import sys
import unittest

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'scripts'))
from build_baseline_guarded import checked_vectors, product_inputs, build_collection


class GuardedIndexTests(unittest.TestCase):
    def test_duplicate_source_ids_rejected(self):
        row = ('B000000001', 'Title', 'Text', Decimal('1.25'), 'Mugs')
        with self.assertRaisesRegex(ValueError, 'DUPLICATE'):
            product_inputs([row, row])

    def test_empty_source_text_cannot_silently_skip_product(self):
        with self.assertRaisesRegex(ValueError, 'EMPTY'):
            product_inputs([('B000000001', '', ' ', Decimal('1'), 'Mugs')])

    def test_source_metadata_keeps_baseline_truncation_and_usd(self):
        ids, texts, metadata = product_inputs([('B000000001', 'T' * 501, None, Decimal('1.25'), 'C' * 201)])
        self.assertEqual(ids, ['B000000001'])
        self.assertEqual(texts, ['T' * 501])
        self.assertEqual(metadata, [{'title': 'T' * 500, 'price': 1.25, 'leaf_category': 'C' * 200}])

    def test_invalid_model_vectors_stop_before_add(self):
        class Model:
            def encode(self, *args, **kwargs): return self.vectors
        model = Model()
        for vectors in (np.zeros((1, 384)), np.ones((1, 383)), np.full((1, 384), np.nan)):
            with self.subTest(shape=vectors.shape), self.assertRaises(ValueError):
                model.vectors = vectors
                checked_vectors(model, ['text'])

    def test_existing_collection_is_not_replaced_or_upserted(self):
        class Client:
            def create_collection(self, **kwargs): raise ValueError('EXISTING_COLLECTION')
            def delete_collection(self, **kwargs): raise AssertionError('DELETE_FORBIDDEN')
            def get_or_create_collection(self, **kwargs): raise AssertionError('REUSE_FORBIDDEN')
        with self.assertRaisesRegex(ValueError, 'EXISTING_COLLECTION'):
            build_collection(Client(), 'products', None, [], [], [])


if __name__ == '__main__': unittest.main()
