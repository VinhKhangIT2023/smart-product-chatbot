"""Explicit MySQL tests only; not collected without the local setup harness.

Immutable synthetic generations are retained under the approved demo policy.
No DROP, DELETE, baseline replacement, provider call or activation occurs.
"""
from concurrent.futures import ThreadPoolExecutor
import copy
import hashlib
import json
import unittest
from uuid import uuid4

from src.catalog_store import CatalogConflict, CatalogStore
from src.catalog_validation import CatalogInvalid
from tests.test_catalog_validation import NOW, manifest, product, wire

CONNECT = None


@unittest.skipIf(CONNECT is None, 'Requires explicit local MySQL harness')
class CatalogStoreMysqlTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.store = CatalogStore(CONNECT, clock=lambda: NOW)
        cls.store.initialize_schema()

    def stage(self, products, *, parent=None):
        version = str(uuid4())
        chunks = [wire({'products': [p]}) for p in products]
        m = manifest(chunks[0], count=len(products))
        m['job_id'] = str(uuid4()); m['parent_version'] = parent
        m['chunks'] = [dict(number=i, sha256=hashlib.sha256(body).hexdigest()) for i, body in enumerate(chunks)]
        body = wire(m)
        self.assertEqual(self.store.receive_manifest(version, body), 'ACCEPTED')
        return version, body, chunks

    def test_idempotent_raw_bytes_and_projection_persist(self):
        version, body, chunks = self.stage([product()])
        self.assertEqual(self.store.receive_manifest(version, body), 'ACCEPTED')
        self.assertTrue(self.store.receive_chunk(version, 0, chunks[0]))
        self.assertFalse(self.store.receive_chunk(version, 0, chunks[0]))
        self.assertEqual(self.store.receive_manifest(version, body), 'UPLOADING')
        with self.assertRaises(CatalogConflict): self.store.receive_manifest(version, body + b' ')
        with self.assertRaises(CatalogConflict): self.store.receive_chunk(version, 0, chunks[0] + b' ')
        before = self.store.snapshot(version)
        restarted = CatalogStore(CONNECT, clock=lambda: NOW)
        self.assertEqual(restarted.snapshot(version), before)
        self.assertEqual(restarted.status(version)['state'], 'UPLOADING')
        self.assertIsNone(restarted.status(version)['proof'])

    def test_cross_chunk_duplicate_rolls_back_entire_chunk_and_byte_count(self):
        version, _, chunks = self.stage([product(), product()])
        self.store.receive_chunk(version, 0, chunks[0])
        before = self.store.snapshot(version, complete=False)
        with self.assertRaisesRegex(CatalogConflict, 'CROSS_CHUNK'):
            self.store.receive_chunk(version, 1, chunks[1])
        self.assertEqual(self.store.snapshot(version, complete=False), before)
        with self.assertRaisesRegex(CatalogInvalid, 'CHUNKS_INCOMPLETE'): self.store.snapshot(version)

    def test_second_generation_changes_price_without_mutating_first(self):
        first, _, c1 = self.stage([product()]); self.store.receive_chunk(first, 0, c1[0])
        original = self.store.snapshot(first)
        changed = product(); changed['content_revision'] = 2
        changed.update(pricing_mode='FIXED_VND', effective_price_vnd=26000, fx_snapshot_id=None)
        second, _, c2 = self.stage([changed], parent=first); self.store.receive_chunk(second, 0, c2[0])
        current = self.store.snapshot(second)
        self.assertEqual(current[0].parent_version, first)
        self.assertEqual(current[1][0].price_vnd, 26000)
        self.assertEqual(self.store.snapshot(first), original)

    def test_concurrent_chunk_retry_commits_one_copy(self):
        version, _, chunks = self.stage([product()])
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda _: self.store.receive_chunk(version, 0, chunks[0]), range(2)))
        self.assertEqual(sorted(results), [False, True])
        self.assertEqual(len(self.store.snapshot(version)[1]), 1)

    def test_job_identity_unique_across_versions(self):
        first, body, _ = self.stage([product()])
        with self.assertRaises(CatalogConflict): self.store.receive_manifest(str(uuid4()), body)
        self.assertEqual(self.store.status(first)['state'], 'ACCEPTED')

    def test_bad_hash_rejected_before_chunk_write(self):
        version, _, chunks = self.stage([product()])
        before = self.store.snapshot(version, complete=False)
        with self.assertRaisesRegex(CatalogInvalid, 'RAW_HASH'): self.store.receive_chunk(version, 0, chunks[0] + b' ')
        self.assertEqual(self.store.snapshot(version, complete=False), before)

    def test_schema_retry_checks_signature_without_rewriting(self):
        self.assertFalse(self.store.initialize_schema())
