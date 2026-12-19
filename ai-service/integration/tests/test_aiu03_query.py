import copy
from dataclasses import replace
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import unittest

from src.catalog_validation import ATTRIBUTES, validate_manifest, validate_product, CatalogInvalid, vnd_from_usd
from aiu03.fixtures import ADMIN, OTHER_CATEGORY, generation
from aiu03.query import GenerationQuery
from aiu03.vendor.product_profiles import compact_profile

NOW=datetime(2026,10,28,tzinfo=timezone.utc)


def row(pid=ADMIN,**attrs):
    a=dict.fromkeys(ATTRIBUTES)
    a.update(product_id=pid,title='Ceramic coffee mug',brand='Maker',material='ceramic',
             category_path='Coffee Mugs',leaf_category='Coffee Mugs',embedding_text='coffee mug')
    a.update(attrs)
    return dict(product_id=pid,content_revision=1,category_id=OTHER_CATEGORY,sellable=True,source='ADMIN',
                attributes=a,source_price_usd=None,pricing_mode='FIXED_VND',effective_price_vnd=25000,fx_snapshot_id=None)


class Store:
    now=NOW
    clock=lambda self:self.now


class QueryTests(unittest.TestCase):
    def view(self,rows=None,*,fx=True,clock=None):
        rows=rows or [row()]
        v,body,_,projected=generation(rows,now=NOW,fx=fx)
        manifest=validate_manifest(body,NOW)
        self.store=Store()
        if clock:self.store.now=clock
        self.projected=projected
        return GenerationQuery(self.store,v,manifest,[validate_product(p,manifest) for p in projected],lambda c:['Coffee Mugs'] if c=='mug' else [])

    def test_admin_uuid_details_global_stats_share_effective_vnd_and_revision(self):
        q=self.view()
        search=q.filter({'category':'mug'},set(),['FIXED_VND'])
        self.assertEqual(search,q.details([ADMIN],['FIXED_VND']))
        self.assertEqual(search,q.filter({},set(),['FIXED_VND'],allow_global=True))
        self.assertEqual(q.price_stats('mug',['FIXED_VND']),dict(min_vnd=25000,max_vnd=25000,avg_vnd=Decimal(25000)))
        self.assertNotIn('price',search[0]);self.assertIsNone(search[0]['source_price_usd'])
        self.assertEqual(search[0]['catalog_version'],q.version)

    def test_unknown_or_unmapped_ids_and_category_do_not_fall_back_to_csv(self):
        q=self.view()
        self.assertEqual(q.details(['MISSING'],['FIXED_VND']),[])
        self.assertEqual(q.filter({'category':'unknown'},set(),['FIXED_VND']),[])
        self.assertIsNone(q.price_stats('unknown',['FIXED_VND']))

    def test_brand_is_exact_material_is_conservative_and_soft_values_remain_soft(self):
        q=self.view()
        for slots,hard in [({'brand':'Make'},{'brand'}),({'material':'wood'},{'material'}),({'material':'unknown'},{'material'})]:
            self.assertEqual(q.filter(dict(category='mug',**slots),hard,['FIXED_VND']),[])
        self.assertEqual(len(q.filter(dict(category='mug',material='gốm'),{'material'},['FIXED_VND'])),1)
        self.assertEqual(len(q.filter(dict(category='mug',material='wood',brand='Other'),set(),['FIXED_VND'])),1)

    def test_brand_exclusion_named_size_and_required_component_veto_survive_near(self):
        q=self.view()
        slots=dict(category='mug',excluded_brands=['Maker'],price_range='0-1')
        self.assertEqual(q.near(slots,set(),['FIXED_VND'],relaxed_field='price_range'),[])
        self.assertEqual(q.filter(dict(category='mug',named_size='King'),set(),['FIXED_VND']),[])
        q=self.view([row(features='mug with handle')])
        self.assertEqual(q.filter(dict(category='mug',requirements=[dict(required=True,polarity='exclude',value='handle')]),set(),['FIXED_VND']),[])

    def test_role_guard_excludes_replacement_from_primary_global(self):
        q=self.view([row(title='Replacement filters for vacuum cleaner')])
        self.assertEqual(q.filter(dict(retrieval_query='vacuum',item_role='primary'),set(),['FIXED_VND'],allow_global=True),[])
        self.assertEqual(len(q.filter(dict(retrieval_query='vacuum',item_role='accessory'),set(),['FIXED_VND'],allow_global=True)),1)

    def test_numeric_size_requires_validated_evidence_and_respects_upper_exact(self):
        q=self.view([row(size_dim1_cm='12.004',size_dim2_cm='8',size_status='recognized',size_confidence='high')])
        for text in ('chính xác 12 x 8 cm','tối đa 12 x 8 cm','12 x 8 cm'):
            self.assertEqual(len(q.filter(dict(category='mug',product_size_text=text),set(),['FIXED_VND'])),1)
        for text in ('dưới 12 x 8 cm','small','12 x 8 x 3 cm'):
            self.assertEqual(q.filter(dict(category='mug',product_size_text=text),set(),['FIXED_VND']),[])
        q=self.view([row(size_raw='12 x 8 cm')])
        self.assertEqual(q.filter(dict(category='mug',product_size_text='12 x 8 cm'),set(),['FIXED_VND']),[])

    def test_mixed_stale_fx_gate_all_paths_and_72h_boundary(self):
        usd=row('BTESTUSD')
        usd.update(source='DATASET1',source_price_usd='1.5',pricing_mode='USD_DERIVED')
        usd['attributes'].update(price='1.5',currency='USD')
        q=self.view([row(),usd])
        modes=['USD_DERIVED','FIXED_VND']
        self.assertEqual(len(q.details([ADMIN,'BTESTUSD'],modes)),2)
        self.store.now=NOW+timedelta(hours=71)
        self.assertEqual(len(q.details([ADMIN,'BTESTUSD'],modes)),2)
        self.store.now=NOW+timedelta(hours=71,microseconds=1)
        for got in (q.details([ADMIN,'BTESTUSD'],modes),q.filter(dict(category='mug'),set(),modes),
                    q.filter({},set(),modes,allow_global=True),q.near(dict(category='mug',price_range='0-1'),set(),modes,relaxed_field='price_range')):
            self.assertEqual([p['product_id'] for p in got],[ADMIN])
        self.assertEqual(q.price_stats('mug',modes)['max_vnd'],25000)
        self.assertEqual(q.details(['BTESTUSD'],['USD_DERIVED']),[])

    def test_fixed_only_without_fx_and_disabled_never_relaxed(self):
        q=self.view(fx=False)
        self.assertEqual(len(q.details([ADMIN],['FIXED_VND'])),1)
        r=row();r['sellable']=False;q=self.view([r])
        self.assertEqual(q.details([ADMIN],['FIXED_VND']),[])
        self.assertEqual(q.near(dict(category='mug'),set(),['FIXED_VND'],relaxed_field='price_range'),[])

    def test_budget_decimal_limits_and_no_float_conversion(self):
        q=self.view()
        self.assertEqual(len(q.filter(dict(category='mug',price_range='24999.999-25000.001'),set(),['FIXED_VND'])),1)
        for bad in ('NaN-100','30000-1','0-1 OR 1=1'):
            with self.assertRaises(CatalogInvalid):q.filter(dict(category='mug',price_range=bad),set(),['FIXED_VND'])
        self.assertEqual(vnd_from_usd(Decimal('1.5'),Decimal('1')),2)

    def test_new_revision_price_image_taxonomy_disable_never_mutates_old_view(self):
        old=self.view();before=old.details([ADMIN],['FIXED_VND'])
        changed=row();changed.update(content_revision=2,effective_price_vnd=27000,media=[dict(position=0,url='https://example.org/new.png')])
        changed['attributes']['title']='New title'
        new=self.view([changed])
        self.assertEqual(new.details([ADMIN],['FIXED_VND'])[0]['effective_price_vnd'],27000)
        self.assertEqual(old.details([ADMIN],['FIXED_VND']),before)
        self.assertNotEqual(compact_profile(old.products[ADMIN].attributes),compact_profile(new.products[ADMIN].attributes))

    def test_fx_price_change_does_not_change_compact_content(self):
        a=row();b=copy.deepcopy(a);b['effective_price_vnd']=99999
        first=self.view([a]);second=self.view([b])
        self.assertEqual(compact_profile(first.products[ADMIN].attributes),compact_profile(second.products[ADMIN].attributes))

    def test_invalid_modes_even_empty_catalog_and_forbidden_relaxation(self):
        q=self.view()
        for modes in ([],['OTHER'],'FIXED_VND'):
            with self.assertRaises(CatalogInvalid):q.details([],modes)
        with self.assertRaises(CatalogInvalid):q.near({},set(),['FIXED_VND'],relaxed_field='excluded_brands')


if __name__=='__main__':unittest.main()
