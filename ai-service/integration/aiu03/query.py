"""One immutable catalog snapshot for search, global, near, details and facts.

CatalogStore.snapshot verifies raw chunks against ai_catalog_products. Never
read the author's products table or a CSV. No request state or active pointer.
"""
from decimal import Decimal, ROUND_HALF_UP
import json

from src.catalog_validation import eligible, integer, require, uuid
from src.catalog_query import budget
from src.color_mapper import resolve_color
from .vendor.material_mapper import resolve_material
from .vendor.query_constraints import accepts
from .vendor.catalog_guard import is_eligible_product
from .vendor.size_normalization import size_request_bounds


def facts(product, version):
    # Explicit source USD is separate; `price` is intentionally absent so the
    # delivered reply helpers cannot accidentally apply their 26,000 constant.
    row = dict(product.attributes)
    row.pop('price', None)
    row.update(product_id=product.id, content_revision=product.revision,
               category_id=product.category_id, catalog_version=version,
               source_price_usd=product.source_usd, effective_price_vnd=product.price_vnd,
               pricing_mode=product.pricing_mode, fx_snapshot_id=product.fx_snapshot_id,
               media=[dict(position=i, url=url) for i, url in product.media])
    for field in ('size_dim1_cm', 'size_dim2_cm'):
        row[field] = Decimal(row[field]) if row[field] is not None else None
    return row


class GenerationQuery:
    def __init__(self, store, version, manifest, products, resolve_categories):
        uuid(version)
        require(len(products) == manifest.product_count and len({p.id for p in products}) == len(products),
                'CATALOG_QUERY_ID_COVERAGE_INVALID')
        self.version, self.manifest, self.clock = version, manifest, store.clock
        self.products = {p.id: p for p in sorted(products, key=lambda p: p.id)}
        self.resolve_categories = resolve_categories

    @classmethod
    def from_store(cls, store, version, expected_manifest_hash, resolve_categories):
        manifest, products = store.snapshot(version)
        require(manifest.sha256 == expected_manifest_hash, 'CATALOG_QUERY_MANIFEST_BINDING_MISMATCH')
        return cls(store, version, manifest, products, resolve_categories)

    def _eligible(self, modes):
        now = self.clock()
        # Validate even empty catalogs by calling the shared policy explicitly.
        require(isinstance(modes, (list, tuple)) and bool(modes) and
                all(isinstance(m, str) and m in ('FIXED_VND', 'USD_DERIVED') for m in modes),
                'CATALOG_ALLOWED_MODES_INVALID')
        return [p for p in self.products.values() if eligible(p, modes, self.manifest.fx, now)]

    def details(self, ids, modes):
        require(isinstance(ids, (list, tuple)) and len(ids) <= 100 and
                all(isinstance(i, str) for i in ids), 'CATALOG_QUERY_IDS_INVALID')
        allowed = {p.id: p for p in self._eligible(modes)}
        return [facts(allowed[i], self.version) for i in dict.fromkeys(ids) if i in allowed]

    def filter(self, slots, hard, modes, limit=20000, excluded_ids=(), *, allow_global=False):
        integer(limit, 1, 40000)
        categories = set(self.resolve_categories(slots.get('category') or ''))
        price = budget(slots['price_range']) if slots.get('price_range') else None
        size = size_request_bounds(slots['product_size_text']) if slots.get('product_size_text') else None
        material = resolve_material(slots.get('material'))
        color = resolve_color(slots['color']) if slots.get('color') else None
        excluded = set(excluded_ids)
        result = []
        for p in self._eligible(modes):
            a = p.attributes
            if p.id in excluded: continue
            if not allow_global and (not categories or a['leaf_category'] not in categories): continue
            if price and not price[0] <= p.price_vnd <= price[1]: continue
            if slots.get('material') and 'material' in hard and (material is None or (a['material'] or '').strip().casefold() != material): continue
            if slots.get('brand') and 'brand' in hard and (a['brand'] or '').strip().casefold() != slots['brand'].strip().casefold(): continue
            if slots.get('color') and 'color' in hard and (color is None or color not in json.loads(a['colors_json'] or '[]')): continue
            if slots.get('product_size_text'):
                if size is None or a['size_status'] != 'recognized' or a['size_confidence'] not in ('high', 'medium'): continue
                dimensions = [Decimal(a[k]) if a[k] is not None else None for k in ('size_dim1_cm', 'size_dim2_cm')]
                if any(d is None or not Decimal(str(lo)) <= d.quantize(Decimal('.01'), rounding=ROUND_HALF_UP) <= Decimal(str(hi))
                       for d, (lo, hi) in zip(dimensions, size, strict=True)): continue
            row = facts(p, self.version)
            if not accepts(row, slots): continue
            if not is_eligible_product(row) and not (allow_global and slots.get('item_role') == 'accessory'): continue
            result.append(row)
            if len(result) == limit: break
        return result

    def near(self, slots, hard, modes, *, relaxed_field, limit=20000, excluded_ids=()):
        require(relaxed_field in ('price_range', 'product_size_text', 'color', 'brand', 'material'),
                'CATALOG_RELAXATION_INVALID')
        relaxed, remaining = dict(slots), set(hard)
        if relaxed_field in ('color', 'brand', 'material'): remaining.discard(relaxed_field)
        else: relaxed[relaxed_field] = None
        return [dict(row, match_type='near', relaxed_constraint=relaxed_field) for row in
                self.filter(relaxed, remaining, modes, limit, excluded_ids)]

    def price_stats(self, category, modes):
        categories = set(self.resolve_categories(category or ''))
        prices = [p.price_vnd for p in self._eligible(modes) if p.attributes['leaf_category'] in categories]
        if not prices: return None
        return dict(min_vnd=min(prices), max_vnd=max(prices),
                    avg_vnd=sum(Decimal(p) for p in prices)/len(prices))
