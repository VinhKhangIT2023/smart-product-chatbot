"""Consume AIU-03 without changing a byte covered by its proof code pins."""
import hashlib
import time
from aiu03.query import GenerationQuery
from aiu03.retrieval import rank


class RetrievalError(RuntimeError):
    pass


class VerifiedRanker:
    def __init__(self,query,artifacts,attempt,proof_body):
        self.query,self.artifacts,self.attempt,self.proof_body=query,artifacts,attempt,proof_body
        from src.catalog_validation import raw_json
        self.proof=raw_json(proof_body)
        artifacts.verify(query.version,attempt,proof_body)
        self.identity=dict(artifact_ref=self.proof['retrieval']['ref'],proof_sha256=hashlib.sha256(proof_body).hexdigest(),
            retrieval_config=self.proof['retrieval']['config'],retrieval_code=self.proof['retrieval']['code_sha256'],
            model_files=self.proof['retrieval']['model_files_sha256'])

    def __call__(self,candidates,modes,text,*,deadline,top_k=12):
        if time.monotonic()>=deadline:raise RetrievalError('RETRIEVAL_DEADLINE')
        rows=rank(self.query,self.artifacts,self.attempt,self.proof_body,candidates,modes,text,top_k)
        if time.monotonic()>=deadline:raise RetrievalError('RETRIEVAL_DEADLINE')
        return rows


class RerankerSeam:
    """Explicit ready/score dependency. No worker autostart or model discovery."""
    def __init__(self,worker,clock=time.monotonic):self.worker,self.clock=worker,clock

    def rank(self,rows,query,*,deadline):
        if not self.worker.ready():raise RetrievalError('RERANKER_NOT_READY')
        remaining=deadline-self.clock()
        if remaining<=0:raise RetrievalError('RERANKER_DEADLINE')
        if len(rows)>64:raise RetrievalError('RERANKER_BATCH_BOUND')
        scores=self.worker.score(query,rows,timeout=min(40,remaining))
        import math
        if self.clock()>deadline:raise RetrievalError('RERANKER_DEADLINE')
        if len(scores)!=len(rows) or any(type(s) not in (int,float) or not math.isfinite(s) for s in scores):
            raise RetrievalError('RERANKER_RESULT_INVALID')
        return [r for _,r in sorted(zip(scores,rows),key=lambda x:-x[0])]


def generation_query(store,version,manifest_hash,resolve_categories):
    return GenerationQuery.from_store(store,version,manifest_hash,resolve_categories)
