"""Same immutable snapshot semantics without retaining every raw document."""
import copy,hashlib,json
from contextlib import contextmanager
from datetime import datetime,timezone
import unittest
from src.catalog_store import CatalogStore
from src.catalog_validation import ATTRIBUTES,CatalogInvalid,validate_manifest,validate_product
from aiu03.fixtures import CATEGORY,generation,wire
from aiu07.controller_snapshot import ControllerCatalogStore

NOW=datetime(2026,11,3,tzinfo=timezone.utc)
def product(pid):
    attrs=dict.fromkeys(ATTRIBUTES);attrs.update(product_id=pid,title='Synthetic '+pid,category_path='Mugs',leaf_category='Mugs')
    return dict(product_id=pid,content_revision=1,category_id=CATEGORY,sellable=True,source='DATASET1',attributes=attrs,
                source_price_usd=None,pricing_mode='FIXED_VND',effective_price_vnd=1000,fx_snapshot_id=None)

class Cursor:
    def __init__(self,fixture):self.fixture=fixture;self.result=[];self.queries=[]
    def execute(self,sql,args):
        self.queries.append(sql);f=self.fixture
        if sql.startswith('SELECT number,sha256,body,'):self.result=copy.deepcopy(f['chunks'])
        elif sql.startswith('SELECT number,sha256,product_count'):self.result=[{k:v for k,v in r.items() if k!='body'} for r in f['chunks']]
        elif sql.startswith('SELECT body FROM'):self.result=[dict(body=r['body']) for r in f['chunks'] if r['number']==args[1]]
        elif sql.startswith('SELECT COUNT(*)'):self.result=[dict(count=len(f['projection']))]
        elif sql.startswith('SELECT product_id,'):
            self.result=[r for r in copy.deepcopy(f['projection']) if len(args)==1 or r['chunk_number']==args[1]]
        else:raise AssertionError(sql)
    def fetchall(self):return self.result
    def fetchone(self):return self.result[0] if self.result else None

def fixture():
    version,manifest,_,rows=generation([product('z'),product('A')],fx=False,now=NOW)
    raw=json.loads(manifest);bodies=[wire(dict(products=[p])) for p in rows]
    raw['chunks']=[dict(number=n,sha256=hashlib.sha256(body).hexdigest()) for n,body in enumerate(bodies)];manifest=wire(raw)
    checked=validate_manifest(manifest,NOW)
    chunks=[dict(number=n,sha256=hashlib.sha256(body).hexdigest(),body=body,product_count=1) for n,body in enumerate(bodies)]
    projection=[]
    for n,source in enumerate(rows):
        p=validate_product(source,checked)
        projection.append(dict(product_id=p.id,chunk_number=n,category_id=p.category_id,content_revision=p.revision,
            sellable=p.sellable,pricing_mode=p.pricing_mode,effective_price_vnd=p.price_vnd,document=wire(source)))
    return dict(version=version,row=dict(manifest_body=manifest,received_bytes=len(manifest)+sum(map(len,bodies))),chunks=chunks,projection=projection)

def reader(cls,data):
    class FixtureReader(cls):
        def __init__(self):self.clock=lambda:NOW;self.cursor=Cursor(data)
        @contextmanager
        def transaction(self):yield self.cursor
        def _generation(self,cursor,version):
            assert version==data['version'];return data['row']
    return FixtureReader()

class ControllerSnapshotTests(unittest.TestCase):
    def test_exact_equivalence_to_frozen_base_and_no_bulk_blob_read(self):
        data=fixture();bounded=reader(ControllerCatalogStore,data)
        self.assertEqual(bounded.snapshot(data['version']),reader(CatalogStore,data).snapshot(data['version']))
        self.assertFalse(any(q.startswith('SELECT number,sha256,body,') for q in bounded.cursor.queries))
        self.assertTrue(all('chunk_number=%s' in q for q in bounded.cursor.queries if q.startswith('SELECT product_id,')))
    def test_partial_snapshot_preserves_base_semantics_and_order(self):
        data=fixture();data['chunks'].pop();data['projection'].pop();data['row']['received_bytes']=len(data['row']['manifest_body'])+len(data['chunks'][0]['body'])
        self.assertEqual(reader(ControllerCatalogStore,data).snapshot(data['version'],complete=False),reader(CatalogStore,data).snapshot(data['version'],complete=False))
        with self.assertRaisesRegex(CatalogInvalid,'CHUNKS_INCOMPLETE'):reader(ControllerCatalogStore,data).snapshot(data['version'])
    def test_corrupt_hash_and_bytes_are_refused(self):
        for field,value in [('sha256','0'*64),('body',b'{}')]:
            data=fixture();data['chunks'][0][field]=value
            with self.subTest(field=field),self.assertRaises(CatalogInvalid):reader(ControllerCatalogStore,data).snapshot(data['version'])
    def test_projection_field_and_raw_document_changes_are_refused(self):
        for field,value in [('content_revision',2),('effective_price_vnd',2),('document',wire(product('other'))),('product_id','wrong')]:
            data=fixture();data['projection'][0][field]=value
            with self.subTest(field=field),self.assertRaisesRegex(CatalogInvalid,'PROJECTION_MISMATCH'):reader(ControllerCatalogStore,data).snapshot(data['version'])
    def test_missing_and_orphan_projection_are_refused(self):
        for orphan in (False,True):
            data=fixture()
            if orphan:
                extra=copy.deepcopy(data['projection'][0]);extra['chunk_number']=99;data['projection'].append(extra)
            else:data['projection'].pop()
            with self.subTest(orphan=orphan),self.assertRaisesRegex(CatalogInvalid,'ID_COVERAGE'):reader(ControllerCatalogStore,data).snapshot(data['version'])
    def test_duplicate_product_across_chunks_is_refused(self):
        data=fixture();data['chunks'][1]['body']=data['chunks'][0]['body'];data['chunks'][1]['sha256']=data['chunks'][0]['sha256']
        m=json.loads(data['row']['manifest_body']);m['chunks'][1]['sha256']=data['chunks'][0]['sha256'];data['row']['manifest_body']=wire(m)
        with self.assertRaisesRegex(CatalogInvalid,'CROSS_CHUNK'):reader(ControllerCatalogStore,data).snapshot(data['version'])
    def test_chunk_counts_and_total_bytes_remain_fenced(self):
        for changed in ('count','total'):
            data=fixture()
            if changed=='count':data['chunks'][0]['product_count']=2
            else:data['row']['received_bytes']+=1
            with self.subTest(changed=changed),self.assertRaises(CatalogInvalid):reader(ControllerCatalogStore,data).snapshot(data['version'])
