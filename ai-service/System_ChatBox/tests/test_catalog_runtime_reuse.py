"""Runtime selection guards; artifact suite separately verifies vector/text/metadata readback."""
from pathlib import Path
import unittest
from unittest.mock import Mock, patch

from src.catalog_runtime import CatalogArtifacts
from src.catalog_validation import CatalogInvalid


class VerifiedPreviousReuseTests(unittest.TestCase):
    def test_bootstrap_does_not_open_another_database_or_artifact(self):
        runtime = CatalogArtifacts(Path('unused'), Mock(), Mock())
        with patch('src.catalog_runtime.CatalogControl') as control, patch('chromadb.PersistentClient') as disk:
            control.return_value.pointer.return_value = {'active_version': None}
            self.assertIsNone(runtime._previous_products())
            control.return_value.proof_record.assert_not_called()
            disk.assert_not_called()

    def test_corrupt_previous_artifact_stops_before_any_vector_reuse(self):
        version = '10101010-1010-4010-8010-101010101010'
        attempt = '20202020-2020-4020-8020-202020202020'
        runtime = CatalogArtifacts(Path('unused'), Mock(), Mock())
        runtime.verify = Mock(side_effect=CatalogInvalid('CATALOG_PROOF_FILE_CHANGED'))
        with patch('src.catalog_runtime.CatalogControl') as control, patch('chromadb.PersistentClient') as disk:
            control.return_value.pointer.return_value = {'active_version': version}
            control.return_value.proof_record.return_value = ({'proof_body': b'original-proof'}, attempt)
            with self.assertRaises(CatalogInvalid): runtime._previous_products()
            runtime.verify.assert_called_once_with(version, attempt, b'original-proof')
            disk.assert_not_called()

    def test_only_exact_verified_version_attempt_is_opened(self):
        version = '10101010-1010-4010-8010-101010101010'
        attempt = '20202020-2020-4020-8020-202020202020'
        store = Mock()
        runtime = CatalogArtifacts(Path('owned-artifacts'), store, Mock())
        events = []
        runtime.verify = Mock(side_effect=lambda *args: events.append('verified'))
        with patch('src.catalog_runtime.CatalogControl') as control, patch('chromadb.PersistentClient') as disk:
            control.return_value.pointer.return_value = {'active_version': version}
            control.return_value.proof_record.return_value = ({'proof_body': b'original-proof'}, attempt)
            client = Mock()
            disk.side_effect = lambda **kwargs: (events.append('open') or client)
            collection = runtime._previous_products()
            self.assertEqual(events, ['verified', 'open'])
            self.assertIs(control.call_args.args[0], store)
            self.assertEqual(Path(disk.call_args.kwargs['path']), (Path('owned-artifacts') / version / attempt / 'products').resolve())
            self.assertFalse(disk.call_args.kwargs['settings'].allow_reset)
            client.get_collection.assert_called_once_with(name='products', embedding_function=None)
            self.assertIs(collection, client.get_collection.return_value)


if __name__ == '__main__': unittest.main()
