"""Explicit AI-test SQL control fixtures; fake proof verifier is clearly scoped.

The runtime/index harness first publishes the real frozen test generation.
These concurrency/fencing tests retain rows and restore that historical pointer
through the same CAS with its real verifier, never by resetting/deleting rows.
"""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import unittest
from uuid import uuid4

from src.catalog_control import CatalogControl
from src.catalog_store import CatalogStore, CatalogConflict
from src.catalog_validation import CatalogInvalid
from tests.test_catalog_validation import NOW, manifest, product, wire

CONNECT = None


@unittest.skipIf(CONNECT is None, 'Requires explicit AI-test harness')
class CatalogControlMysqlTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.store=CatalogStore(CONNECT,clock=lambda:NOW)
        cls.control=CatalogControl(cls.store)
        cls.control.verify_schema()

    def stage(self, parent=None, complete=True):
        version=str(uuid4());chunk=wire({'products':[product()]})
        value=manifest(chunk);value.update(job_id=str(uuid4()),parent_version=parent)
        body=wire(value);self.store.receive_manifest(version,body)
        if complete:self.store.receive_chunk(version,0,chunk)
        return version,value['job_id'],hashlib.sha256(body).hexdigest()

    def claim(self):
        with self.control.build_lock() as locked:
            self.assertTrue(locked)
            claim=self.control.claim_next()
            self.assertIsNotNone(claim)
            return claim

    def ready(self, parent=None):
        args=self.stage(parent)
        self.control.prepare(*args);claim=self.claim()
        self.assertEqual(claim.version,args[0])
        # Lifecycle double only; this is not index/model or quality evidence.
        proof=wire(dict(version=args[0],job_id=args[1],manifest_sha256=args[2],
                        product_index=dict(ref=f'catalog:{args[0]}/{claim.attempt}/products'),
                        category_index=dict(ref=f'catalog:{args[0]}/{claim.attempt}/categories')))
        self.control.finish(claim,proof)
        return args,proof

    @staticmethod
    def fake_verify(version,attempt,proof):pass

    def activate(self,args,expected):
        return self.control.activate(*args,expected,self.fake_verify)

    def test_schema_retry_old_marker_and_reader_separation(self):
        self.assertFalse(self.control.initialize_schema())
        self.assertFalse(self.store.initialize_schema())
        self.control.verify_schema()

    def test_prepare_incomplete_conflict_idempotence_failure_retained(self):
        args=self.stage(complete=False)
        with self.assertRaisesRegex(CatalogInvalid,'CHUNKS_INCOMPLETE'):self.control.prepare(*args)
        self.assertEqual(self.store.status(args[0])['state'],'ACCEPTED')
        args=self.stage()
        with self.assertRaises(CatalogConflict):self.control.prepare(args[0],str(uuid4()),args[2])
        self.assertEqual(self.control.prepare(*args),('PREPARING',True))
        self.assertEqual(self.control.prepare(*args),('PREPARING',False))
        claim=self.claim();self.control.finish(claim,failed=True)
        self.assertEqual(self.control.prepare(*args),('FAILED',False))
        self.assertIsNone(self.store.status(args[0])['proof'])

    def test_expired_lease_takeover_rejects_late_finish_and_heartbeat(self):
        args=self.stage();self.control.prepare(*args);old=self.claim()
        self.control.heartbeat(old)
        with self.store.transaction() as cursor:
            cursor.execute('UPDATE ai_generation_preparations SET lease_until=TIMESTAMPADD(SECOND,-1,UTC_TIMESTAMP(6)) WHERE version=%s AND lease_owner=%s',(old.version,old.owner))
        new=self.claim();self.assertNotEqual(old.owner,new.owner);self.assertNotEqual(old.attempt,new.attempt)
        with self.assertRaisesRegex(CatalogConflict,'LEASE_LOST'):self.control.finish(old,failed=True)
        with self.assertRaisesRegex(CatalogConflict,'LEASE_LOST'):self.control.heartbeat(old)
        self.control.finish(new,failed=True)

    def test_named_build_lock_serializes_process_connections(self):
        with self.control.build_lock() as first:
            self.assertTrue(first)
            with self.control.build_lock() as second:self.assertFalse(second)
        with self.control.build_lock() as after:self.assertTrue(after)

    def test_live_lease_blocks_other_generation_after_build_lock_release(self):
        first=self.stage();second=self.stage()
        self.control.prepare(*first);self.control.prepare(*second)
        claim=self.claim()
        with self.control.build_lock() as locked:
            self.assertTrue(locked)
            self.assertIsNone(self.control.claim_next())
        self.control.finish(claim,failed=True)
        next_claim=self.claim()
        self.assertEqual(next_claim.version,second[0])
        self.control.finish(next_claim,failed=True)

    def test_wrong_proof_binding_does_not_commit_ready(self):
        args=self.stage();self.control.prepare(*args);claim=self.claim()
        with self.assertRaisesRegex(CatalogInvalid,'PROOF_BINDING'):
            self.control.finish(claim,wire(dict(version=str(uuid4()))))
        self.assertEqual(self.store.status(args[0])['state'],'PREPARING')
        self.control.finish(claim,failed=True)

    def test_operator_retry_requires_failed_same_identity_and_new_attempt(self):
        args=self.stage()
        with self.assertRaisesRegex(CatalogConflict,'REQUIRES_FAILED'):self.control.retry_failed(*args)
        self.control.prepare(*args);old=self.claim();self.control.finish(old,failed=True)
        with self.assertRaises(CatalogConflict):self.control.retry_failed(args[0],str(uuid4()),args[2])
        self.assertEqual(self.control.retry_failed(*args),'PREPARING')
        fresh=self.claim();self.assertNotEqual(fresh.attempt,old.attempt)
        self.control.finish(fresh,failed=True)

    def test_activate_not_ready_bad_hash_and_failed_verifier_keep_pointer(self):
        before=self.control.pointer();args=self.stage(parent=before['active_version'])
        with self.assertRaisesRegex(CatalogConflict,'NOT_READY'):self.activate(args,before['active_version'])
        ready,_=self.ready(parent=before['active_version'])
        with self.assertRaises(CatalogConflict):self.activate((ready[0],ready[1],'b'*64),before['active_version'])
        def broken(*args):raise CatalogInvalid('CATALOG_INDEX_HASH_MISMATCH')
        with self.assertRaises(CatalogInvalid):self.control.activate(*ready,before['active_version'],broken)
        self.assertEqual(self.control.pointer(),before)

    def test_concurrent_cas_one_winner_and_idempotent_ack_lost(self):
        before=self.control.pointer();expected=before['active_version']
        first,_=self.ready(parent=expected);second,_=self.ready(parent=expected)
        def activate(args):
            try:return self.activate(args,expected)['active_version']
            except CatalogConflict:return 'CONFLICT'
        with ThreadPoolExecutor(max_workers=2) as pool:outcomes=list(pool.map(activate,[first,second]))
        self.assertEqual(outcomes.count('CONFLICT'),1)
        after=self.control.pointer();self.assertEqual(after['revision'],before['revision']+1)
        winner=first if after['active_version']==first[0] else second
        self.assertEqual(self.activate(winner,None),after) # Target already current/hash exact.
        restarted=CatalogControl(CatalogStore(CONNECT,clock=lambda:NOW))
        self.assertEqual(restarted.pointer(),after)

    def test_first_publication_parent_and_historical_rollback_cas(self):
        current=self.control.pointer()['active_version']
        stale,_=self.ready(parent=None)
        with self.assertRaisesRegex(CatalogConflict,'PARENT_VERSION'):self.activate(stale,current)
        first,_=self.ready(parent=current);self.activate(first,current)
        second,_=self.ready(parent=first[0]);self.activate(second,first[0])
        before=self.control.pointer()
        with self.assertRaisesRegex(CatalogConflict,'POINTER_CONFLICT'):self.activate(first,current)
        self.assertEqual(self.control.pointer(),before)
        rolled=self.activate(first,second[0])
        self.assertEqual(rolled['revision'],before['revision']+1)
        self.assertEqual(self.store.status(second[0])['state'],'ACTIVE') # Historical only.


if __name__=='__main__':unittest.main()
