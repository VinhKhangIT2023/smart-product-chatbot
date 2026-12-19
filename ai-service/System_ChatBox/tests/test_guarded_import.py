import importlib.util
from pathlib import Path
from decimal import Decimal
import unittest
from unittest.mock import MagicMock, patch
import ssl

spec = importlib.util.spec_from_file_location('guarded_import', Path(__file__).resolve().parents[1] / 'scripts/import_catalog_guarded.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class GuardedSourceConversionTests(unittest.TestCase):
    def row(self):
        raw = {name: '' for name in module.HEADER}
        raw.update(product_id='B000000001', title='Mug – cốc', main_category='Home_and_Kitchen',
                   price='1.23', currency='USD', leaf_category='Coffee Mugs', embedding_text='coffee mug',
                   details_json='{"Size": "12 cm"}', colors_json='["Black"]', source_row='0')
        raw.update({name: '0' for name in module.FLAGS})
        return raw

    def test_missing_size_is_null_source_price_exact_and_json_text_preserved(self):
        raw = self.row()
        converted = dict(zip(module.HEADER, module.convert_row(raw)))
        self.assertIsNone(converted['size_dim1_cm'])
        self.assertEqual(converted['price'], Decimal('1.23'))
        self.assertEqual(converted['title'], raw['title'])
        self.assertEqual(converted['details_json'], raw['details_json'])
        self.assertEqual(converted['source_row'], 0)

    def test_non_finite_negative_zero_and_excess_precision_rejected(self):
        for value in ('NaN', 'Infinity', '-1', '0', '.1234567'):
            with self.subTest(value=value):
                raw = self.row(); raw['price'] = value
                with self.assertRaises(ValueError): module.convert_row(raw)

    def test_flags_and_source_row_not_coerced(self):
        for name, value in (('source_row', '-1'), ('source_row', '1.0'), ('has_image_url', '2')):
            with self.subTest(name=name, value=value):
                raw = self.row(); raw[name] = value
                with self.assertRaises(ValueError): module.convert_row(raw)

    def test_missing_required_and_wrong_currency_or_id_rejected(self):
        for name, value in (('title', ''), ('currency', 'VND'), ('product_id', 'bad id')):
            with self.subTest(name=name):
                raw = self.row(); raw[name] = value
                with self.assertRaises(ValueError): module.convert_row(raw)

    def test_json_structure_and_extra_column_rejected(self):
        for change in ({'details_json': '[]'}, {'colors_json': '{}'}, {'extra': 'x'}):
            with self.subTest(change=change):
                raw = self.row(); raw.update(change)
                with self.assertRaises(ValueError): module.convert_row(raw)

    def test_existing_schema_blocks_before_ddl(self):
        connection = MagicMock()
        cursor = connection.cursor.return_value.__enter__.return_value
        cursor.fetchone.return_value = (1,)
        with self.assertRaisesRegex(ValueError, 'TARGET_SCHEMA_NOT_EMPTY'):
            module.create_fresh(connection, 'thesis_ai_test')
        self.assertEqual(cursor.execute.call_count, 1)
        self.assertIn('information_schema.tables', cursor.execute.call_args.args[0])


class LocalTlsBoundaryTests(unittest.TestCase):
    def test_root_account_rejected_before_connect(self):
        with patch.object(module.connect_local.__globals__['pymysql'], 'connect') as connect:
            with self.assertRaisesRegex(ValueError, 'UNAPPROVED_LOCAL_ACCOUNT'):
                module.connect_local('root', 'synthetic-not-a-credential')
            connect.assert_not_called()

    def test_ca_required_and_nonlocal_host_rejected(self):
        from src.local_mysql import LocalPinnedContext
        context = LocalPinnedContext()
        self.assertEqual(context.verify_mode, ssl.CERT_REQUIRED)
        self.assertGreaterEqual(context.minimum_version, ssl.TLSVersion.TLSv1_2)
        with patch.object(ssl.SSLContext, 'wrap_socket') as parent:
            with self.assertRaisesRegex(ssl.SSLCertVerificationError, 'LOCAL_HOST_REQUIRED'):
                context.wrap_socket(MagicMock(), server_hostname='example.com')
            parent.assert_not_called()

    def test_wrong_pin_closes_tls_socket_before_authentication(self):
        from src.local_mysql import LocalPinnedContext
        context = LocalPinnedContext()
        wrapped = MagicMock()
        wrapped.getpeercert.return_value = b'synthetic-wrong-server'
        with patch.object(ssl.SSLContext, 'wrap_socket', return_value=wrapped):
            with self.assertRaisesRegex(ssl.SSLCertVerificationError, 'LOCAL_SERVER_PIN_MISMATCH'):
                context.wrap_socket(MagicMock(), server_hostname='localhost')
        wrapped.close.assert_called_once()


if __name__ == '__main__': unittest.main()
