"""The same frozen snapshot checks, retaining raw/projection bytes one chunk at a time.

Only AIU07 controllers use this store. Model children and the immutable AIU03
base keep their original reader. No validation, transaction or ordering changes.
"""
from src.catalog_store import CatalogStore,MAX_TOTAL
from src.catalog_validation import MAX_BODY,integer,raw_json,require,validate_chunk,validate_manifest,validate_product


class ControllerCatalogStore(CatalogStore):
    def snapshot(self,version,*,complete=True):
        with self.transaction() as cursor:
            row=self._generation(cursor,version)
            manifest=validate_manifest(row['manifest_body'],self.clock())
            # Fetch metadata first: a buffered MySQL cursor must not retain all
            # raw bodies and all projection documents alongside both parses.
            cursor.execute('SELECT number,sha256,product_count FROM ai_catalog_chunks WHERE version=%s ORDER BY number',(version,))
            chunks=cursor.fetchall()
            if complete:require(len(chunks)==len(manifest.chunks),'CATALOG_CHUNKS_INCOMPLETE')
            checked=[];seen=set();total=len(row['manifest_body'])
            for chunk in chunks:
                number=chunk['number'];integer(number,0,len(manifest.chunks)-1)
                require(chunk['sha256']==manifest.chunks[number],'CATALOG_STORED_CHUNK_CORRUPT')
                cursor.execute('SELECT body FROM ai_catalog_chunks WHERE version=%s AND number=%s',(version,number))
                stored=cursor.fetchone();require(stored is not None,'CATALOG_STORED_CHUNK_CORRUPT')
                body=stored['body'];products=validate_chunk(body,number,manifest)
                require(len(products)==chunk['product_count'],'CATALOG_STORED_CHUNK_COUNT_MISMATCH')
                total+=len(body)
                from_raw={p.id:p for p in products}
                documents={p.id:document for p,document in zip(products,raw_json(body)['products'],strict=True)}
                require(not seen.intersection(from_raw),'CATALOG_CROSS_CHUNK_ID_CONFLICT')
                seen.update(from_raw)
                cursor.execute('SELECT product_id,chunk_number,category_id,content_revision,sellable,pricing_mode,effective_price_vnd,document FROM ai_catalog_products WHERE version=%s AND chunk_number=%s ORDER BY product_id',(version,number))
                projection=cursor.fetchall()
                require(len(projection)==len(from_raw),'CATALOG_SQL_ID_COVERAGE_MISMATCH')
                projected=set()
                for item in projection:
                    document=raw_json(item['document'],limit=MAX_BODY)
                    p=validate_product(document,manifest)
                    require(p.id==item['product_id'] and p.id not in projected and p==from_raw.get(p.id)
                            and item['chunk_number']==number and documents.get(p.id)==document
                            and (p.category_id,p.revision,p.sellable,p.pricing_mode,p.price_vnd)==
                                (item['category_id'],item['content_revision'],bool(item['sellable']),item['pricing_mode'],item['effective_price_vnd']),
                            'CATALOG_SQL_PROJECTION_MISMATCH')
                    projected.add(p.id);checked.append(p)
                # Do not carry one chunk's raw representations into the next.
                del body,stored,products,from_raw,documents,projection
            require(total==row['received_bytes'] and total<=MAX_TOTAL,'CATALOG_STORED_TOTAL_SIZE_MISMATCH')
            # Also catches orphan/extra projections referring to missing chunks.
            cursor.execute('SELECT COUNT(*) count FROM ai_catalog_products WHERE version=%s',(version,))
            require(cursor.fetchone()['count']==len(checked),'CATALOG_SQL_ID_COVERAGE_MISMATCH')
            if complete:require(len(checked)==manifest.product_count,'CATALOG_TOTAL_PRODUCT_COUNT_INVALID')
            return manifest,tuple(sorted(checked,key=lambda p:p.id))
