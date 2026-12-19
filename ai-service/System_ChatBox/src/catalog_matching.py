"""Source matching/hints bound to one immutable generation, model and indexes."""
from threading import Lock

import numpy as np

from .catalog_validation import eligible, integer, require, uuid
from .category_mapper import DEFAULT_MIN_SCORE, DEFAULT_TOP_N, _lookup_hints
from .vector_search import build_query_text, _cosine_sim


class GenerationMatching:
    def __init__(self, version, manifest, products, model, product_index, category_index, clock):
        uuid(version)
        self.version,self.manifest,self.model = version,manifest,model
        self.products = {p.id:p for p in products}
        self.product_index,self.category_index,self.clock = product_index,category_index,clock
        category_ids = {p.category_id for p in products}
        self.leaf_labels = {c.leaf_label for c in manifest.taxonomy if c.id in category_ids}
        self.category_membership_count = len(category_ids)
        self._category_cache = {}
        self._cache_lock = Lock()

    def resolve_categories(self, text, top_n=DEFAULT_TOP_N, min_score=DEFAULT_MIN_SCORE):
        if not text or not text.strip(): return []
        integer(top_n,1,100)
        require(isinstance(min_score,(int,float)) and -1 <= min_score <= 1, 'CATALOG_CATEGORY_THRESHOLD_INVALID')
        key = (text.strip().lower(),top_n,min_score)
        with self._cache_lock:
            if key in self._category_cache: return list(self._category_cache[key])
        matched = [label for label in _lookup_hints(text) if label in self.leaf_labels]
        if self.category_membership_count:
            vector = self.model.encode(text,normalize_embeddings=True)
            # Full UUID/path coverage includes repeated leaf labels. Query only
            # product-bearing nodes and deduplicate before applying top_n so
            # repeated paths cannot consume the source's five label positions.
            found = self.category_index.query(query_embeddings=[vector.tolist()],n_results=self.category_membership_count,
                                               where={'product_count':{'$gt':0}},include=['metadatas','distances'])
            labels = []
            for meta,distance in zip(found['metadatas'][0],found['distances'][0],strict=True):
                require(meta['leaf_label'] in self.leaf_labels and np.isfinite(distance), 'CATALOG_CATEGORY_QUERY_INVALID')
                label = meta['leaf_label']
                if label not in labels: labels.append(label)
                if len(labels) > top_n: break
                if 1-distance >= min_score and label not in matched: matched.append(label)
        with self._cache_lock: self._category_cache[key] = tuple(matched)
        return list(matched)

    def rank(self, candidates, slots, modes, top_k=5, extra_signals=None):
        integer(top_k,1,100)
        now = self.clock()
        allowed = []
        for candidate in candidates:
            p = self.products.get(candidate.get('product_id'))
            require(p is not None, 'CATALOG_CANDIDATE_ID_OUTSIDE_GENERATION')
            if eligible(p,modes,self.manifest.fx,now): allowed.append(candidate)
        if not allowed: return []
        query = build_query_text(slots,extra_signals)
        if not query.strip(): return allowed[:top_k]  # Same empty-query source fallback.
        ids = [p['product_id'] for p in allowed]
        stored = self.product_index.get(ids=ids,include=['embeddings'])
        require(set(stored['ids']) == set(ids) and len(stored['ids']) == len(ids), 'CATALOG_MATCHING_INDEX_ID_MISSING')
        vectors = dict(zip(stored['ids'],stored['embeddings'],strict=True))
        query_vector = np.asarray(self.model.encode(query,normalize_embeddings=True))
        require(query_vector.shape == (384,) and np.isfinite(query_vector).all(), 'CATALOG_MATCHING_QUERY_VECTOR_INVALID')
        scored = []
        for candidate in allowed:
            vector = np.asarray(vectors[candidate['product_id']])
            require(vector.shape == (384,) and np.isfinite(vector).all(), 'CATALOG_MATCHING_PRODUCT_VECTOR_INVALID')
            score = _cosine_sim(vector,query_vector)
            require(np.isfinite(score),'CATALOG_MATCHING_SCORE_INVALID')
            enriched = dict(candidate)
            enriched['_similarity_score'] = round(score,4)
            scored.append(enriched)
        scored.sort(key=lambda p:p['_similarity_score'],reverse=True)
        return scored[:top_k]
