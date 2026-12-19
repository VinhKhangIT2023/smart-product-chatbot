"""Frozen-source preservation and prepared-base rejection at the build seam."""
from copy import deepcopy
import hashlib
import json
from pathlib import Path
from types import SimpleNamespace as N
import tempfile
import unittest
from unittest.mock import patch

from aiu06.retrieval import (_BuildCacheArtifacts, artifact_files, snapshot_artifact,
                             code_hashes)
from src.catalog_artifacts import artifact_path, digest_json

OLD = '132633b8-f4b4-43a3-9c22-88ebb4497117'
NEW = '08d78b81-9209-469e-a933-b91edf11fd13'
PARENT = '8f6c5ed7-d6bb-4a71-8c1d-128e7f901073'
NEXT = '63181039-89ee-496a-81bb-47384f587527'


class CacheTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / 'frozen'
        self.source = artifact_path(self.root, OLD, PARENT)
        self.source.mkdir(parents=True)
        for name in ('products', 'categories'):
            (self.source / name).mkdir()
            (self.source / name / 'chroma.sqlite3').write_bytes(b'frozen-' + name.encode())
        for name in ('profiles.json', 'vectors.npy', 'lexical.json'):
            (self.source / name).write_bytes(name.encode())
        base = dict(version=OLD, job_id='old-job', manifest_sha256='old-manifest', chunk_hashes=['old'],
                    proof_schema_version='catalog-proof-v1', product_index=dict(count=1, ref='old', encoded_vectors=1, reused_vectors=0),
                    category_index=dict(count=1, ref='old', encoded_vectors=1, reused_vectors=0))
        self.base = base
        (self.source / 'proof.json').write_text(json.dumps(base))
        self.v2 = json.dumps(dict(base, proof_schema_version='catalog-proof-v2', retrieval=dict(count=1, ref='old', encoded_vectors=1, reused_vectors=0))).encode()
        (self.source / 'retrieval-proof.json').write_bytes(self.v2)
        self.manifest = N(schema_version='v1', fx='same', taxonomy=[N(id='one')], job_id='new-job', sha256='new-manifest', chunks=['new'])
        self.products = [N(id='one', revision=1)]
        self.store = N(snapshot=lambda _: (self.manifest, self.products))
        self.control = N(pointer=lambda: dict(active_version=OLD, revision=11),
                         proof_record=lambda _: ({'proof_body': self.v2}, PARENT))
        self.cache = _BuildCacheArtifacts(self.root, self.store, None, {})
        self.before = artifact_files(self.source)
        self.control_patch = patch('src.catalog_control.CatalogControl', return_value=self.control)
        self.control_patch.start()
        self.addCleanup(self.control_patch.stop)

    def test_actual_verifier_mutation_is_confined_to_copy(self):
        def mutating_verifier(instance, version, attempt, body):
            copied = artifact_path(instance.root, version, attempt)
            self.assertNotEqual(copied, self.source)
            (copied / 'products/chroma.sqlite3').write_bytes(b'acquire-write-appended')
            return 'fully-checked'
        with patch('aiu06.retrieval.CompactArtifacts.verify', autospec=True, side_effect=mutating_verifier):
            self.assertEqual(self.cache.verify(OLD, PARENT, self.v2), 'fully-checked')
        self.assertEqual(artifact_files(self.source), self.before)

    def test_rebind_uses_new_identity_without_copying_historical_v3(self):
        (self.source / 'retrieval-proof-v3.json').write_bytes(b'old-reranker')
        before = artifact_files(self.source)
        with patch.object(self.cache, 'verify') as verify:
            proof = json.loads(self.cache.build(NEW, NEXT, self.manifest, self.products))
        verify.assert_any_call(OLD, PARENT, self.v2)
        self.assertEqual(proof['version'], NEW)
        self.assertEqual(proof['retrieval']['ref'], f'catalog:{NEW}/{NEXT}/compact')
        self.assertEqual(proof['product_index']['encoded_vectors'], 0)
        self.assertEqual(proof['category_index']['reused_vectors'], 1)
        self.assertFalse((artifact_path(self.root, NEW, NEXT) / 'retrieval-proof-v3.json').exists())
        self.assertEqual(artifact_files(self.source), before)

    def test_changed_semantics_use_normal_builder(self):
        for field in ('products', 'schema_version', 'fx', 'taxonomy'):
            manifest = deepcopy(self.manifest)
            products = deepcopy(self.products)
            if field == 'products':
                products[0].revision = 2
            elif field == 'taxonomy':
                manifest.taxonomy = [N(id='different')]
            else:
                setattr(manifest, field, 'different')
            with self.subTest(field=field), patch('aiu06.retrieval.CompactArtifacts.build', return_value=b'normal') as normal:
                self.assertEqual(self.cache.build(NEW, NEXT, manifest, products), b'normal')
                normal.assert_called_once()

    def test_bad_parent_never_creates_destination(self):
        with patch.object(self.cache, 'verify', side_effect=ValueError('bad-parent')):
            with self.assertRaisesRegex(ValueError, 'bad-parent'):
                self.cache.build(NEW, NEXT, self.manifest, self.products)
        self.assertFalse(artifact_path(self.root, NEW, NEXT).exists())

    def test_reuse_only_rejects_changed_data_before_normal_builder_or_encode(self):
        self.cache.reuse_only=True
        changed=deepcopy(self.products);changed[0].revision=2
        with patch('aiu06.retrieval.CompactArtifacts.build') as normal:
            with self.assertRaisesRegex(Exception,'BGE_REUSE_INPUT_CHANGED_NO_REEMBED'):
                self.cache.build(NEW,NEXT,self.manifest,changed)
            normal.assert_not_called()
        self.assertEqual(artifact_files(self.source),self.before)

    def test_reuse_only_rejects_missing_parent_before_normal_builder(self):
        self.cache.reuse_only=True;self.control.pointer=lambda:dict(active_version=None,revision=0)
        with patch('aiu06.retrieval.CompactArtifacts.build') as normal:
            with self.assertRaisesRegex(Exception,'BGE_REUSE_PARENT_REQUIRED'):
                self.cache.build(NEW,NEXT,self.manifest,self.products)
            normal.assert_not_called()
        self.assertFalse(artifact_path(self.root, NEW, NEXT).exists())

    def test_bad_destination_is_never_returned(self):
        with patch.object(self.cache, 'verify', side_effect=[None, ValueError('bad-copy')]):
            with self.assertRaisesRegex(ValueError, 'bad-copy'):
                self.cache.build(NEW, NEXT, self.manifest, self.products)
        self.assertEqual(artifact_files(self.source), self.before)

    def test_existing_attempt_never_overwritten(self):
        target = artifact_path(self.root, NEW, NEXT)
        target.mkdir(parents=True)
        (target / 'sentinel').write_bytes(b'keep')
        with patch.object(self.cache, 'verify'), self.assertRaises(FileExistsError):
            self.cache.build(NEW, NEXT, self.manifest, self.products)
        self.assertEqual((target / 'sentinel').read_bytes(), b'keep')

    def test_live_sqlite_sidecars_rejected(self):
        for suffix in ('-wal', '-shm', '-journal'):
            path = self.source / ('products/chroma.sqlite3' + suffix)
            path.write_bytes(b'live')
            with self.subTest(suffix=suffix), self.assertRaisesRegex(Exception, 'SOURCE_NOT_FROZEN'):
                snapshot_artifact(self.root, OLD, PARENT, Path(self.temp.name) / suffix)
            path.unlink()

    def test_copy_corruption_is_detected(self):
        original = __import__('shutil').copytree
        def corrupt(source, target, *args, **kwargs):
            result = original(source, target, *args, **kwargs)
            if Path(target).name == PARENT:
                (Path(target) / 'vectors.npy').write_bytes(b'corrupted')
            return result
        with patch('aiu06.retrieval.shutil.copytree', side_effect=corrupt), self.assertRaisesRegex(Exception, 'SNAPSHOT_CHANGED'):
            snapshot_artifact(self.root, OLD, PARENT, Path(self.temp.name) / 'copy')
        self.assertEqual(artifact_files(self.source), self.before)

    def prepared(self):
        destination = Path(self.temp.name) / 'prepared'
        source = snapshot_artifact(self.root, OLD, PARENT, destination)
        # Fixture already-prepared v2 base; runtime must independently verify
        # the final lease attempt, and reject stale inputs before that step.
        prepared_path = artifact_path(destination, NEW, PARENT)
        prepared_path.parent.mkdir(parents=True)
        __import__('shutil').copytree(source, prepared_path)
        receipt = dict(version=NEW, attempt=PARENT, manifest_sha256=self.manifest.sha256, job_id=self.manifest.job_id,
                       parent_pointer=self.control.pointer(), parent_attempt=PARENT,
                       parent_proof_sha256=hashlib.sha256(self.v2).hexdigest(), code_sha256=code_hashes(),
                       model_files_sha256=digest_json({}), files=artifact_files(prepared_path))
        (destination / 'prepared.json').write_text(json.dumps(receipt))
        return destination, receipt

    def test_prepared_runtime_rebinds_and_still_runs_full_destination_verifier(self):
        destination, receipt = self.prepared()
        cache = _BuildCacheArtifacts(self.root, self.store, None, {}, prepared_root=destination)
        with patch.object(cache, 'verify') as verify:
            body = cache.build(NEW, NEXT, self.manifest, self.products)
        verify.assert_called_once_with(NEW, NEXT, body)
        self.assertEqual(artifact_files(self.source), self.before)

    def test_stale_prepared_identity_rejects_without_fallback(self):
        destination, receipt = self.prepared()
        for key in ('version', 'manifest_sha256', 'job_id', 'parent_attempt', 'parent_proof_sha256', 'code_sha256', 'model_files_sha256', 'parent_pointer'):
            value = deepcopy(receipt)
            value[key] = 'changed'
            (destination / 'prepared.json').write_text(json.dumps(value))
            cache = _BuildCacheArtifacts(self.root, self.store, None, {}, prepared_root=destination)
            with self.subTest(key=key), patch('aiu06.retrieval.CompactArtifacts.build') as fallback:
                with self.assertRaisesRegex(Exception, 'PREPARED_BINDING_CHANGED'):
                    cache.build(NEW, NEXT, self.manifest, self.products)
                fallback.assert_not_called()

    def test_corrupted_prepared_file_rejected(self):
        destination, receipt = self.prepared()
        (artifact_path(destination, NEW, PARENT) / 'vectors.npy').write_bytes(b'changed')
        cache = _BuildCacheArtifacts(self.root, self.store, None, {}, prepared_root=destination)
        with self.assertRaisesRegex(Exception, 'PREPARED_FILES_CHANGED'):
            cache.build(NEW, NEXT, self.manifest, self.products)


if __name__ == '__main__':
    unittest.main()
