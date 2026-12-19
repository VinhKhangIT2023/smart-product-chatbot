"""Actual VND SQL rules/statistics with synthetic generations in AI-test only."""
from datetime import timedelta
from decimal import Decimal
import hashlib
import unittest
from uuid import uuid4

from src.catalog_query import GenerationQuery
from src.catalog_store import CatalogStore
from src.catalog_validation import CatalogInvalid
from tests.test_catalog_validation import NOW, manifest, product, wire

CONNECT = None


@unittest.skipIf(CONNECT is None,'Requires explicit local MySQL harness')
class CatalogQueryMysqlTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.store = CatalogStore(CONNECT,clock=lambda:NOW)
        first = product()
        first['attributes'].update(brand='Ken Store',size_status='recognized',size_confidence='high',size_dim1_cm='12',size_dim2_cm='8')
        fixed = product()
        fixed.update(product_id='F000000001',pricing_mode='FIXED_VND',effective_price_vnd=26000,fx_snapshot_id=None)
        fixed['attributes'].update(product_id=fixed['product_id'],brand='Other',colors_json='["White"]')
        disabled = product()
        disabled.update(product_id='X000000001',sellable=False)
        disabled['attributes']['product_id'] = disabled['product_id']
        cls.version = str(uuid4())
        chunk = wire(dict(products=[first,fixed,disabled]))
        m = manifest(chunk,count=3);m['job_id']=str(uuid4())
        cls.store.receive_manifest(cls.version,wire(m));cls.store.receive_chunk(cls.version,0,chunk)
        cls.manifest = cls.store.snapshot(cls.version)[0]

    def query(self, *, now=NOW, resolver=None):
        store = CatalogStore(CONNECT,clock=lambda:now)
        return GenerationQuery(store,self.version,self.manifest,resolver or (lambda text:['Coffee Mugs']),
                               parse_size=lambda text:(12,8) if text=='12x8cm' else None,size_tolerance=.20)

    def test_vnd_budget_does_not_compare_to_source_usd_or_26000_constant(self):
        query = self.query()
        got = query.filter(dict(price_range='0-100'),set(),['USD_DERIVED','FIXED_VND'])
        self.assertEqual([p['product_id'] for p in got],['B000000001'])
        self.assertEqual(got[0]['effective_price_vnd'],2)
        self.assertEqual(got[0]['price'],Decimal('1.5'))
        got = query.filter(dict(price_range='25999-26000'),set(),['USD_DERIVED','FIXED_VND'])
        self.assertEqual([p['product_id'] for p in got],['F000000001'])

    def test_expired_fx_cannot_return_derived_even_after_budget_relaxed(self):
        query = self.query(now=NOW+timedelta(days=3))
        self.assertEqual([p['product_id'] for p in query.filter({},set(),['USD_DERIVED','FIXED_VND'])],['F000000001'])
        self.assertEqual(query.filter({},set(),['USD_DERIVED']),[])

    def test_fixed_only_caller_mode_and_disabled_status_never_relaxed(self):
        got = self.query().filter({},set(),['FIXED_VND'])
        self.assertEqual([p['product_id'] for p in got],['F000000001'])
        got = self.query().filter({},set(),['FIXED_VND','USD_DERIVED'])
        self.assertEqual(len(got),2)
        self.assertNotIn('X000000001',[p['product_id'] for p in got])

    def test_soft_brand_color_do_not_filter_and_hard_color_uses_json_membership(self):
        query = self.query()
        slots = dict(brand='ken store',color='đen')
        self.assertEqual(len(query.filter(slots,set(),['FIXED_VND','USD_DERIVED'])),2)
        self.assertEqual([p['product_id'] for p in query.filter(slots,{'brand','color'},['FIXED_VND','USD_DERIVED'])],['B000000001'])
        self.assertEqual(query.filter(dict(color='unrecognized color'),{'color'},['FIXED_VND','USD_DERIVED']),[])

    def test_size_null_and_source_recognized_confidence_before_limit(self):
        query = self.query()
        self.assertEqual([p['product_id'] for p in query.filter(dict(product_size_text='12x8cm'),set(),['FIXED_VND','USD_DERIVED'],limit=1)],['B000000001'])
        self.assertEqual(len(query.filter(dict(product_size_text='cỡ vừa'),set(),['FIXED_VND','USD_DERIVED'])),2)

    def test_unmapped_category_keeps_fb04_limitation_without_losing_eligibility(self):
        query = self.query(resolver=lambda text:[])
        self.assertEqual(len(query.filter(dict(category='not mapped'),set(),['FIXED_VND'])),1)
        self.assertIsNone(query.price_stats('not mapped',['FIXED_VND']))

    def test_statistics_use_effective_vnd_and_stale_or_fixed_only_modes(self):
        stats = self.query().price_stats('cốc',['FIXED_VND','USD_DERIVED'])
        self.assertEqual((stats['min_vnd'],stats['max_vnd'],stats['avg_vnd']),(2,26000,Decimal('13001')))
        stats = self.query(now=NOW+timedelta(days=3)).price_stats('cốc',['FIXED_VND','USD_DERIVED'])
        self.assertEqual((stats['min_vnd'],stats['max_vnd']),(26000,26000))

    def test_invalid_budget_mode_and_sql_injection_not_silently_ignored(self):
        query = self.query()
        for value in ('0-100 OR 1=1','NaN-100','200-100','0--1'):
            with self.assertRaises(CatalogInvalid): query.filter(dict(price_range=value),set(),['FIXED_VND'])
        with self.assertRaises(CatalogInvalid): query.filter({},set(),['OTHER'])
        self.assertEqual(query.filter(dict(brand="' OR 1=1 --"),{'brand'},['FIXED_VND','USD_DERIVED']),[])

