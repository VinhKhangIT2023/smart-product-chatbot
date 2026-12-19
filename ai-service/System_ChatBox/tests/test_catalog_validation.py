import copy
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import hashlib
import json
import unittest

from src.catalog_validation import (
    ATTRIBUTES, CatalogInvalid, MAX_VND, eligible, epoch, raw_json,
    validate_chunk, validate_manifest, validate_product, vnd_from_usd,
)

NOW = datetime(2026, 10, 10, 0, 0, tzinfo=timezone.utc)
JOB = '10101010-1010-4010-8010-101010101010'
CATEGORY = '20202020-2020-4020-8020-202020202020'
FX = '30303030-3030-4030-8030-303030303030'
ADMIN = '40404040-4040-4040-8040-404040404040'


def wire(value):
    return json.dumps(value, ensure_ascii=False, separators=(',', ':')).encode('utf-8')


def product():
    attrs = dict.fromkeys(ATTRIBUTES)
    attrs.update(product_id='B000000001', title='Cốc cà phê', price='1.5', currency='USD',
                 category_path='Coffee Mugs', leaf_category='Coffee Mugs', embedding_text='coffee mug',
                 colors_json='["Black"]', details_json='{"Material":"Ceramic"}', source_row='0')
    return dict(product_id=attrs['product_id'], content_revision=1, category_id=CATEGORY,
                sellable=True, source='DATASET1', attributes=attrs, source_price_usd='1.5',
                pricing_mode='USD_DERIVED', effective_price_vnd=2, fx_snapshot_id=FX)


def manifest(chunk, count=1):
    return dict(job_id=JOB, parent_version=None, schema_version='catalog-v1', product_count=count,
                chunks=[dict(number=0, sha256=hashlib.sha256(chunk).hexdigest())] if count else [],
                fx_snapshot=dict(id=FX, provider='ExchangeRate-API', base='USD', quote='VND', rate='1',
                                 source_updated_at='2026-10-09T00:00:00Z', fetched_at='2026-10-09T00:02:00Z',
                                 next_update_at=None, rounding='HALF_UP', max_age_hours=72),
                taxonomy_count=1, taxonomy=[dict(category_id=CATEGORY, name='Coffee Mugs', parent_id=None,
                                                normalized_path='Coffee Mugs', leaf_label='Coffee Mugs')])


class CatalogWireTests(unittest.TestCase):
    def test_media_public_asset_metadata_and_rejects_private_or_ambiguous_paths(self):
        p = product()
        public = '/media/94dc6b50-4e1d-4677-a59a-0a47d9bfb272'
        p['media'] = [dict(position=0, url=public)]
        m = validate_manifest(wire(manifest(wire({'products': [p]}))), NOW)
        self.assertEqual(validate_product(p, m).media, ((0, public),))
        for url in (public+'?preview=1', public+'#x', public+'/../x', '//evil.test/a',
                    '/api/admin'+public, 'http://127.0.0.1:8080'+public, 'file:///tmp/a',
                    '/media/94dc6b50-4e1d-1677-a59a-0a47d9bfb272'):
            with self.subTest(url=url), self.assertRaises(CatalogInvalid):
                p['media'][0]['url'] = url
                validate_product(p, m)

    def setUp(self):
        self.p = product()
        self.chunk = wire({'products': [self.p]})
        self.m = manifest(self.chunk)
        self.checked = validate_manifest(wire(self.m), NOW)

    def rejects_product(self, field, value):
        changed = copy.deepcopy(self.p)
        changed[field] = value
        with self.assertRaises(CatalogInvalid): validate_product(changed, self.checked)

    def test_source_id_unicode_null_and_json_cell_preserved_without_mutation(self):
        before = copy.deepcopy(self.p)
        checked = validate_chunk(self.chunk, 0, self.checked)[0]
        self.assertEqual(checked.id, 'B000000001')
        self.assertEqual(checked.price_vnd, 2)
        self.assertIsNone(checked.attributes['size_dim1_cm'])
        self.assertEqual(checked.attributes['colors_json'], '["Black"]')
        self.assertEqual(checked.attributes['title'], 'Cốc cà phê')
        self.assertEqual(self.p, before)
        with self.assertRaises(TypeError): checked.attributes['title'] = 'changed'

    def test_hash_uses_raw_bytes_including_whitespace(self):
        with self.assertRaisesRegex(CatalogInvalid, 'RAW_HASH'):
            validate_chunk(self.chunk + b' ', 0, self.checked)
        padded = b' ' + wire(self.m) + b'\n'
        parsed = validate_manifest(padded, NOW)
        self.assertEqual(parsed.sha256, hashlib.sha256(padded).hexdigest())
        self.assertNotEqual(parsed.sha256, self.checked.sha256)

    def test_malformed_nonfinite_duplicate_and_non_utf8_wire_rejected(self):
        for body in (b'{"a":1,"a":2}', b'{"a":NaN}', b'{"a":Infinity}', b'\xff', b'[]', b'{}x', b''):
            with self.subTest(body=body), self.assertRaises(CatalogInvalid): raw_json(body)

    def test_numeric_booleans_strings_and_floats_never_coerced(self):
        for field, values in [('content_revision', [True, '1', 1.0, 0]),
                              ('effective_price_vnd', [True, '2', 2.0, 0, MAX_VND + 1]),
                              ('sellable', [1, 'true']), ('source_price_usd', [1.5, 'NaN', '0', '-1'])]:
            for value in values:
                with self.subTest(field=field, value=value): self.rejects_product(field, value)

    def test_untrusted_enum_and_uuid_shapes_return_safe_validation_errors(self):
        for field, value in [('source', []), ('pricing_mode', {}), ('category_id', {}),
                             ('product_id', 'bad id'), ('fx_snapshot_id', FX.upper())]:
            # This UUID contains no hex letters, so use a genuinely noncanonical value.
            if field == 'fx_snapshot_id': value = 'AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA'
            self.rejects_product(field, value)

    def test_39_attribute_shape_and_string_encoding_are_enforced(self):
        for change in ({'extra': 'x'}, {'price': Decimal('1.5')}, {'title': '\ud800'}, {'title': 'a\0b'},
                       {'colors_json': []}, {'details_json': '[]'}, {'colors_json': '{}'},
                       {'colors_json': '"[\\"Black\\"]"'}, {'has_image_url': '2'},
                       {'size_dim1_cm': '0'}, {'source_row': '-1'}):
            changed = copy.deepcopy(self.p)
            changed['attributes'].update(change)
            with self.subTest(change=change), self.assertRaises(CatalogInvalid):
                validate_product(changed, self.checked)

    def test_money_and_fx_mapping_disagreement_rejected(self):
        for field, value in [('effective_price_vnd', 3), ('fx_snapshot_id', None), ('source_price_usd', '2')]:
            self.rejects_product(field, value)
        changed = copy.deepcopy(self.p)
        changed['attributes']['price'] = None
        with self.assertRaisesRegex(CatalogInvalid, 'SOURCE_PRICE'): validate_product(changed, self.checked)

    def test_admin_fixed_vnd_needs_no_fake_usd_or_size_and_keeps_uuid(self):
        changed = copy.deepcopy(self.p)
        changed.update(product_id=ADMIN, source='ADMIN', pricing_mode='FIXED_VND',
                       source_price_usd=None, effective_price_vnd=25000, fx_snapshot_id=None)
        changed['attributes'].update(product_id=ADMIN, price=None, currency=None, source_row=None)
        checked = validate_product(changed, self.checked)
        self.assertEqual(checked.id, ADMIN)
        self.assertTrue(eligible(checked, ['FIXED_VND'], None, NOW))
        changed['attributes']['source_file'] = 'fake-amazon'
        with self.assertRaisesRegex(CatalogInvalid, 'PROVENANCE'): validate_product(changed, self.checked)
        changed['attributes']['source_file'] = None
        changed['product_id'] = changed['attributes']['product_id'] = 'ADM_' + ADMIN
        # The prefixed ID exceeds canonical UUID length before UUID parsing.
        with self.assertRaisesRegex(CatalogInvalid, 'FIELD_TOO_LARGE'): validate_product(changed, self.checked)

    def test_null_price_only_unsellable_derived_and_fixed_always_priced(self):
        changed = copy.deepcopy(self.p)
        changed.update(effective_price_vnd=None, fx_snapshot_id=None, sellable=False)
        checked = validate_product(changed, self.checked)
        self.assertFalse(eligible(checked, ['USD_DERIVED'], self.checked.fx, NOW))
        changed['sellable'] = True
        with self.assertRaises(CatalogInvalid): validate_product(changed, self.checked)
        changed.update(sellable=False, pricing_mode='FIXED_VND')
        with self.assertRaises(CatalogInvalid): validate_product(changed, self.checked)

    def test_category_id_path_leaf_and_parent_consistency(self):
        for name, value in [('category_path', 'Other > Coffee Mugs'), ('leaf_category', 'Other')]:
            changed = copy.deepcopy(self.p); changed['attributes'][name] = value
            with self.assertRaises(CatalogInvalid): validate_product(changed, self.checked)
        for change in ({'parent_id': ADMIN}, {'normalized_path': 'Other'}, {'leaf_label': 'Other'}):
            changed = copy.deepcopy(self.m); changed['taxonomy'][0].update(change)
            with self.subTest(change=change), self.assertRaises(CatalogInvalid): validate_manifest(wire(changed), NOW)

    def test_duplicate_ids_paths_and_chunk_numbers_fail(self):
        duplicate = wire({'products': [self.p, self.p]})
        checked = validate_manifest(wire(manifest(duplicate, count=2)), NOW)
        with self.assertRaisesRegex(CatalogInvalid, 'DUPLICATE_PRODUCT'): validate_chunk(duplicate, 0, checked)
        for field, value in [('taxonomy', self.m['taxonomy'] * 2), ('chunks', [dict(number=1, sha256='a'*64)])]:
            changed = copy.deepcopy(self.m); changed[field] = value
            if field == 'taxonomy': changed['taxonomy_count'] = 2
            with self.assertRaises(CatalogInvalid): validate_manifest(wire(changed), NOW)

    def test_empty_catalog_and_taxonomy_can_be_received(self):
        empty = manifest(b'', count=0)
        empty.update(taxonomy=[], taxonomy_count=0, fx_snapshot=None)
        checked = validate_manifest(wire(empty), NOW)
        self.assertEqual(checked.product_count, 0)
        with self.assertRaises(CatalogInvalid): validate_chunk(b'{}', 0, checked)

    def test_media_https_position_and_no_fetch(self):
        changed = copy.deepcopy(self.p)
        changed['media'] = [dict(position=0, url='https://example.com/ảnh.jpg')]
        self.assertEqual(validate_product(changed, self.checked).media[0][0], 0)
        for media in ([dict(position=0, url='http://example.com/a')],
                      [dict(position=0, url='https://secret@example.com/a')],
                      [dict(position=0, url='file:///local.jpg')],
                      [dict(position=10, url='https://example.com/a')], changed['media'] * 2):
            changed['media'] = media
            with self.assertRaises(CatalogInvalid): validate_product(changed, self.checked)

    def test_field_and_product_byte_limits(self):
        changed = copy.deepcopy(self.p)
        changed['attributes']['description'] = 'đ' * 32768
        with self.assertRaisesRegex(CatalogInvalid, 'FIELD_TOO_LARGE'): validate_product(changed, self.checked)
        for field in ('description', 'features', 'embedding_text', 'material', 'style'):
            changed['attributes'][field] = 'x' * 60000
        with self.assertRaisesRegex(CatalogInvalid, 'PRODUCT_TOO_LARGE'): validate_product(changed, self.checked)


class ExactPricingTests(unittest.TestCase):
    def test_half_up_one_vnd_without_thousand_rounding_or_float(self):
        self.assertEqual(vnd_from_usd(Decimal('1.5'), Decimal('1')), 2)
        self.assertEqual(vnd_from_usd(Decimal('19.99'), Decimal('25952.992012')), 518800)
        for args in [(1.5, Decimal(1)), (Decimal('NaN'), Decimal(1)), (Decimal(1), Decimal('-1')),
                     (Decimal('0.0001'), Decimal(1)), (Decimal(MAX_VND), Decimal(2))]:
            with self.assertRaises(CatalogInvalid): vnd_from_usd(*args)

    def test_72h_boundary_future_and_one_nanosecond_after_are_exact(self):
        m = manifest(b'ignored')
        m['fx_snapshot'].update(source_updated_at='2026-10-07T00:00:00.000000001Z', fetched_at='2026-10-07T00:00:01Z')
        fx = validate_manifest(wire(m), NOW).fx
        self.assertTrue(fx.available(NOW))
        self.assertFalse(fx.available(NOW + timedelta(microseconds=1)))
        self.assertFalse(fx.available(NOW - timedelta(days=4)))
        self.assertEqual(epoch('2026-10-10T00:00:00.123456789Z') % 1, Decimal('.123456789'))

    def test_fixed_only_and_sellable_are_never_relaxed_by_near(self):
        p = product(); chunk = wire({'products': [p]})
        m = validate_manifest(wire(manifest(chunk)), NOW)
        checked = validate_product(p, m)
        self.assertTrue(eligible(checked, ['USD_DERIVED'], m.fx, NOW))
        self.assertFalse(eligible(checked, ['FIXED_VND'], m.fx, NOW))
        self.assertFalse(eligible(checked, ['USD_DERIVED'], m.fx, NOW + timedelta(days=3)))
        p['sellable'] = False
        self.assertFalse(eligible(validate_product(p, m), ['USD_DERIVED'], m.fx, NOW))
        for modes in ([], ['OTHER'], [[]], 'USD_DERIVED'):
            with self.assertRaises(CatalogInvalid): eligible(checked, modes, m.fx, NOW)

    def test_future_fetch_wrong_currency_and_non_utc_clock_rejected(self):
        for change in ({'fetched_at': '2026-10-11T00:00:00Z'}, {'quote': 'USD'}, {'rate': 1},
                       {'max_age_hours': True}, {'source_updated_at': '2026-10-09T00:00:00+07:00'}):
            m = manifest(b'ignored'); m['fx_snapshot'].update(change)
            with self.assertRaises(CatalogInvalid): validate_manifest(wire(m), NOW)
        with self.assertRaises(CatalogInvalid): validate_manifest(wire(manifest(b'ignored')), NOW.replace(tzinfo=None))


if __name__ == '__main__': unittest.main()
