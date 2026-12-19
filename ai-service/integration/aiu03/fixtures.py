"""Public source sample + synthetic ADMIN data; never clone demo SQL rows."""
import copy
import csv
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
from uuid import uuid4, uuid5, NAMESPACE_URL
from src.catalog_validation import ATTRIBUTES, vnd_from_usd
from decimal import Decimal

ADMIN = '40a03000-0000-4000-8000-000000000001'
CATEGORY = '40a03000-0000-4000-8000-000000000002'
OTHER_CATEGORY = '40a03000-0000-4000-8000-000000000003'


def wire(value):
    return json.dumps(value, ensure_ascii=False, separators=(',', ':'), allow_nan=False).encode()


def products(source_csv):
    with Path(source_csv).open(encoding='utf-8-sig', newline='') as stream:
        row = next(csv.DictReader(stream))
    # Keep the source row's 39 cells; only normalize empty strings to null,
    # matching the wire projection's nullable string schema.
    attrs = {k:row[k] if row[k] else None for k in ATTRIBUTES}
    source = dict(product_id=row['product_id'],content_revision=1,category_id=CATEGORY,sellable=True,
                  source='DATASET1',attributes=attrs,source_price_usd=row['price'],pricing_mode='USD_DERIVED',
                  effective_price_vnd=None,fx_snapshot_id=None)
    admin_attrs = dict.fromkeys(ATTRIBUTES)
    admin_attrs.update(product_id=ADMIN,title='AIU-03 synthetic ceramic coffee mug',brand='Fixture Maker',
        material='ceramic',size_raw='12 x 8 cm',category_path='AIU-03 Synthetic Mugs',leaf_category='AIU-03 Synthetic Mugs',
        embedding_text='synthetic ceramic coffee mug',features='Without handle; synthetic test fixture')
    admin = dict(product_id=ADMIN,content_revision=1,category_id=OTHER_CATEGORY,sellable=True,source='ADMIN',
                 attributes=admin_attrs,source_price_usd=None,pricing_mode='FIXED_VND',effective_price_vnd=25000,
                 fx_snapshot_id=None,media=[dict(position=0,url='/media/40a03000-0000-4000-8000-000000000004')])
    return [source,admin]


def generation(rows, *, parent=None, rate='25000.123456', fx=True, now=None):
    now = now or datetime.now(timezone.utc)
    rows = sorted(copy.deepcopy(rows),key=lambda p:p['product_id'])
    snapshot = dict(id=str(uuid4()),provider='SYNTHETIC_NO_PROVIDER',base='USD',quote='VND',rate=rate,
        source_updated_at=(now-timedelta(hours=1)).isoformat(),fetched_at=now.isoformat(),next_update_at=None,
        rounding='HALF_UP',max_age_hours=72) if fx else None
    taxonomy = {}
    for p in rows:
        attrs = p['attributes']
        # Source paths can contain parents; build exactly the path hierarchy.
        names = [name.strip() for name in attrs['category_path'].split('>')]
        parent_id, path = None, ''
        for i,name in enumerate(names):
            path = path+' > '+name if path else name
            if path not in taxonomy:
                taxonomy[path] = dict(category_id=p['category_id'] if i == len(names)-1 else str(uuid5(NAMESPACE_URL,'aiu03-fixture:'+path)),name=name,
                    parent_id=parent_id,normalized_path=path,leaf_label=name)
            parent_id = taxonomy[path]['category_id']
        p['category_id'] = parent_id
        if p['pricing_mode'] == 'USD_DERIVED':
            p['effective_price_vnd'] = vnd_from_usd(Decimal(p['source_price_usd']),Decimal(rate)) if snapshot else None
            p['fx_snapshot_id'] = snapshot['id'] if snapshot else None
            if snapshot is None: p['sellable'] = False
    chunk = wire(dict(products=rows))
    manifest = dict(job_id=str(uuid4()),parent_version=parent,schema_version='catalog-v1',product_count=len(rows),
        chunks=[dict(number=0,sha256=hashlib.sha256(chunk).hexdigest())],fx_snapshot=snapshot,
        taxonomy_count=len(taxonomy),taxonomy=list(taxonomy.values()))
    return str(uuid4()),wire(manifest),chunk,rows
