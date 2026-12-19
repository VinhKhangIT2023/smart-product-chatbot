"""Counter and stopped-checkpoint fences; no SQL/model/provider calls."""
import unittest
from aiu07.fresh_phase import require_build_vectors
from aiu06.serial_runtime import SerialError
from aiu07_retry_failed import require_retry_state
from aiu07.maintenance_service import require_pending_build


class ReuseFences(unittest.TestCase):
    def test_only_exact_explicit_retry_can_enter_the_existing_worker(self):
        m=dict(schema='aiu07-reuse-maintenance-v1',successor='v',retry=dict(failed_attempt='a',attempts=1))
        row=dict(version='v',attempt='a',attempts=1,lease_owner=None,lease_until=None)
        require_pending_build([row],m)
        for key,value in dict(version='other',attempt='other',attempts=2,lease_owner='live',lease_until='live').items():
            changed=dict(row);changed[key]=value
            with self.subTest(key=key),self.assertRaises(Exception):require_pending_build([changed],m)
        with self.assertRaises(Exception):require_pending_build([row,row],m)
        with self.assertRaises(Exception):require_pending_build([row],dict(schema='aiu07-fresh-maintenance-v1',successor='v'))

    def test_reuse_rejects_any_encoding_or_partial_reuse(self):
        require_build_vectors('build-reuse',dict(retrieval=dict(encoded_vectors=0,reused_vectors=15718)),15718)
        for encoded,reused in ((1,15717),(15718,0),(0,15717),(False,15718)):
            with self.assertRaises(SerialError):require_build_vectors('build-reuse',dict(retrieval=dict(encoded_vectors=encoded,reused_vectors=reused)),15718)
        with self.assertRaises(SerialError):require_build_vectors('build-fresh',dict(retrieval=dict(encoded_vectors=0,reused_vectors=15718)),15718)

    def test_retry_requires_exact_failed_attempt_without_a_live_lease(self):
        pin=dict(version='v',job='j',manifest_hash='h',failed_attempt='a',failed_attempts=1,parent='p',ai_revision=41,parent_manifest_hash='m',parent_proof_sha256='proof')
        row=dict(version='v',job_id='j',manifest_sha256='h',state='FAILED')
        prep=dict(attempt='a',attempts=1,lease_owner=None,lease_until=None)
        pointer=dict(active_version='p',revision=41,manifest_sha256='m',proof_sha256='proof')
        require_retry_state(row,prep,pin,pointer)
        for original,changes in ((row,dict(state='PREPARING',version='other',job_id='other',manifest_sha256='other')),
                                 (prep,dict(attempt='other',attempts=2,lease_owner='live',lease_until='live')),
                                 (pointer,dict(active_version='other',revision=42,manifest_sha256='other',proof_sha256='other'))):
            for key,value in changes.items():
                modified=dict(original);modified[key]=value
                with self.subTest(key=key),self.assertRaises(SerialError):
                    require_retry_state(modified if original is row else row,modified if original is prep else prep,pin,modified if original is pointer else pointer)
