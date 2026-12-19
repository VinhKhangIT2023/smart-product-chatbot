"""Generation-bound rules and statistics with exact effective VND prices.

Retains the delivered category/brand/color/size rule choices. Eligibility is an
additional technical constraint and remains in every query, including near.
"""
from decimal import Decimal
import json
import re

from .catalog_validation import MAX_VND, eligible, integer, raw_json, require, uuid, validate_product
from .color_mapper import resolve_color


def attribute(name):
    require(name in {'leaf_category','brand','colors_json','size_status','size_confidence','size_dim1_cm','size_dim2_cm'}, 'CATALOG_QUERY_FIELD_INVALID')
    return f"JSON_UNQUOTE(JSON_EXTRACT(CONVERT(document USING utf8mb4),'$.attributes.{name}'))"


def budget(value):
    require(isinstance(value,str) and len(value) <= 64, 'CATALOG_BUDGET_INVALID')
    match = re.fullmatch(r'([0-9]{1,20}(?:\.[0-9]{1,12})?)-([0-9]{1,20}(?:\.[0-9]{1,12})?)',value)
    require(match is not None, 'CATALOG_BUDGET_INVALID')
    lo,hi = Decimal(match[1]),Decimal(match[2])
    require(0 <= lo <= hi <= MAX_VND, 'CATALOG_BUDGET_INVALID')
    return lo,hi


def candidate(product):
    result = dict(product.attributes)
    result.update(content_revision=product.revision,category_id=product.category_id,
                  price=product.source_usd,effective_price_vnd=product.price_vnd,
                  pricing_mode=product.pricing_mode,fx_snapshot_id=product.fx_snapshot_id)
    for field in ('size_dim1_cm','size_dim2_cm'):
        result[field] = Decimal(result[field]) if result[field] is not None else None
    return result


class GenerationQuery:
    def __init__(self, store, version, manifest, resolve_categories, *, parse_size, size_tolerance):
        uuid(version)
        require(Decimal(0) <= Decimal(str(size_tolerance)) < Decimal(1), 'CATALOG_SIZE_TOLERANCE_INVALID')
        self.store,self.version,self.manifest = store,version,manifest
        self.resolve_categories,self.parse_size,self.size_tolerance = resolve_categories,parse_size,Decimal(str(size_tolerance))
        require(store.status(version)['manifest_sha256'] == manifest.sha256, 'CATALOG_QUERY_MANIFEST_BINDING_MISMATCH')

    def _base(self, modes):
        # Validate caller modes even for an empty catalog; derive FX availability
        # from the clock for this query, never cache the72h decision.
        require(isinstance(modes,(list,tuple)) and bool(modes) and all(isinstance(mode,str) and mode in ('FIXED_VND','USD_DERIVED') for mode in modes), 'CATALOG_ALLOWED_MODES_INVALID')
        now = self.store.clock()
        actual = [m for m in dict.fromkeys(modes) if m == 'FIXED_VND' or (self.manifest.fx is not None and self.manifest.fx.available(now))]
        if not actual: return None,[],now
        clauses = ['version=%s','sellable=1','effective_price_vnd IS NOT NULL','effective_price_vnd>0',
                   'pricing_mode IN ('+','.join('%s' for _ in actual)+')']
        return clauses,[self.version,*actual],now

    def _category(self, clauses, params, category):
        if category:
            matched = self.resolve_categories(category)
            if matched:
                clauses.append(attribute('leaf_category')+' COLLATE utf8mb4_0900_ai_ci IN ('+','.join('%s' for _ in matched)+')')
                params.extend(matched)
            # FB04 retained: unmapped category omits the category predicate.

    def filter(self, slots, hard, modes, limit=30):
        integer(limit,1,100)
        clauses,params,now = self._base(modes)
        if clauses is None: return []
        self._category(clauses,params,slots.get('category'))
        if slots.get('color') and 'color' in hard:
            color = resolve_color(slots['color'])
            if not color: return []
            # Unknown nullable colors cannot satisfy a hard color request.
            clauses.append('JSON_CONTAINS('+attribute('colors_json')+',%s)=1')
            params.append(json.dumps(color,ensure_ascii=False))
        if slots.get('brand') and 'brand' in hard:
            clauses.append(attribute('brand')+' COLLATE utf8mb4_0900_ai_ci LIKE %s')
            params.append('%'+slots['brand']+'%')
        if slots.get('product_size_text'):
            pair = self.parse_size(slots['product_size_text'])
            if pair:
                clauses.extend([attribute('size_status')+"='recognized'",attribute('size_confidence')+" IN ('high','medium')"])
                for field,size in zip(('size_dim1_cm','size_dim2_cm'),pair,strict=True):
                    dimension = Decimal(str(size))
                    clauses.append('CAST('+attribute(field)+' AS DECIMAL(24,12)) BETWEEN %s AND %s')
                    params.extend([dimension*(1-self.size_tolerance),dimension*(1+self.size_tolerance)])
            # Unparsed size retained as source baseline limitation; no fake cm.
        if slots.get('price_range'):
            lo,hi = budget(slots['price_range'])
            clauses.append('effective_price_vnd BETWEEN %s AND %s')
            params.extend([lo,hi])
        params.append(limit)
        with self.store.transaction() as cursor:
            cursor.execute('SELECT product_id,category_id,content_revision,sellable,pricing_mode,effective_price_vnd,document FROM ai_catalog_products WHERE '+' AND '.join(clauses)+' ORDER BY product_id LIMIT %s',params)
            rows = cursor.fetchall()
        products = []
        for row in rows:
            p = validate_product(raw_json(row['document']),self.manifest)
            require((p.id,p.category_id,p.revision,p.sellable,p.pricing_mode,p.price_vnd) ==
                    (row['product_id'],row['category_id'],row['content_revision'],bool(row['sellable']),row['pricing_mode'],row['effective_price_vnd']),
                    'CATALOG_QUERY_SQL_PROJECTION_MISMATCH')
            products.append(p)
        require(all(eligible(p,modes,self.manifest.fx,now) for p in products), 'CATALOG_QUERY_ELIGIBILITY_MISMATCH')
        return [candidate(p) for p in products]

    def price_stats(self, category, modes):
        if not category: return None
        matched = self.resolve_categories(category)
        if not matched: return None  # Source stats require a mapped category.
        clauses,params,_ = self._base(modes)
        if clauses is None: return None
        clauses.append(attribute('leaf_category')+' COLLATE utf8mb4_0900_ai_ci IN ('+','.join('%s' for _ in matched)+')')
        params.extend(matched)
        with self.store.transaction() as cursor:
            cursor.execute('SELECT MIN(effective_price_vnd) min_p,MAX(effective_price_vnd) max_p,AVG(effective_price_vnd) avg_p FROM ai_catalog_products WHERE '+' AND '.join(clauses),params)
            row = cursor.fetchone()
        if row['min_p'] is None: return None
        return dict(min_vnd=int(row['min_p']),max_vnd=int(row['max_p']),avg_vnd=row['avg_p'])
