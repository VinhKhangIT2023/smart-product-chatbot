from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import Mock, patch
from uuid import uuid4

from aiu04.context import ContextError
from continuous_demo.publication import ActivePublication


class ActivePublicationTest(TestCase):
    def setUp(self):
        self.control = Mock()
        self.store = Mock()
        self.publication = ActivePublication(self.control, self.store, Mock())
        self.before = dict(active_version=str(uuid4()), revision=1, manifest_sha256="a" * 64)
        self.after = dict(active_version=str(uuid4()), revision=2, manifest_sha256="b" * 64)

    def select(self, pointer):
        self.control.pointer.return_value = pointer
        self.control.proof_record.return_value = (dict(
            state="ACTIVE", manifest_sha256=pointer["manifest_sha256"], proof_body=b"proof"), "attempt")
        self.store.snapshot.return_value = (SimpleNamespace(
            sha256=pointer["manifest_sha256"], product_count=0), ())

    @patch("continuous_demo.publication.SerialProduct")
    def test_cache_and_rebind_only_to_new_publication(self, ranker):
        self.select(self.before)
        old = self.publication.current()
        self.assertIs(self.publication.current(), old)
        self.assertEqual(ranker.call_count, 1)
        old_binding = SimpleNamespace(generation=self.before["active_version"], publication_revision=1)
        self.assertTrue(self.publication.matches(old_binding, self.before))

        self.select(self.after)
        self.assertFalse(self.publication.matches(old_binding, self.before))
        pointer, _ = self.publication.current()
        self.assertEqual(pointer, self.after)
        self.assertEqual(ranker.call_count, 2)
        self.assertEqual(ranker.call_args.args[0].version, self.after["active_version"])

    @patch("continuous_demo.publication.SerialProduct")
    def test_switch_mid_load_discards_unstable_ranker(self, ranker):
        self.select(self.before)
        self.control.pointer.side_effect = [self.before, self.after]
        with self.assertRaisesRegex(ContextError, "CATALOG_PUBLICATION_CHANGED"):
            self.publication.current()
        self.assertIsNone(self.publication.active)
