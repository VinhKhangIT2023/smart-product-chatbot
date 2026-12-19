"""Bound restart recovery for the continuous catalog worker."""
import json

from src.catalog_control import CatalogControl
from src.catalog_sync import CatalogService


class ContinuousCatalogControl(CatalogControl):
    # An interrupted build may need one additional claim. Completed failures
    # still follow the separate, one-retry rule in prepare().
    MAX_BUILD_ATTEMPTS = 3

    def __init__(self, store, stop_file):
        super().__init__(store)
        self.stop_file = stop_file

    def prepare(self, version, job_id, manifest_sha256):
        state, added = super().prepare(version, job_id, manifest_sha256)
        if state != "FAILED" or self.stop_file.exists():
            return state, added
        with self.store.transaction() as cursor:
            pointer = self._pointer(cursor, lock=True)
            row = self.store._generation(cursor, version, lock=True)
            self._identity(row, job_id, manifest_sha256)
            if row["state"] != "FAILED" or row["parent_version"] != pointer["active_version"]:
                return row["state"], False
            cursor.execute("SELECT attempts,lease_owner,lease_until FROM ai_generation_preparations "
                           "WHERE version=%s FOR UPDATE", (version,))
            attempt = cursor.fetchone()
            if (row["error_code"] != "CATALOG_PREPARATION_FAILED" or row["proof_body"] is not None
                    or attempt is None or attempt["attempts"] != 1
                    or attempt["lease_owner"] is not None or attempt["lease_until"] is not None):
                return state, added
            cursor.execute("UPDATE ai_catalog_generations SET state='PREPARING',error_code=NULL WHERE version=%s",
                           (version,))
            return "PREPARING", True

    def claim_next(self):
        if self.stop_file.exists():
            return None
        claim = super().claim_next()
        if claim is None:
            return None
        with self.store.transaction() as cursor:
            self.store._generation(cursor, claim.version, lock=True)
            self._fence(cursor, claim)
            cursor.execute("SELECT attempts FROM ai_generation_preparations WHERE version=%s", (claim.version,))
            if cursor.fetchone()["attempts"] <= self.MAX_BUILD_ATTEMPTS:
                return claim
        super().finish(claim, failed=True)
        return None

    @staticmethod
    def _release(cursor, claim):
        cursor.execute("UPDATE ai_generation_preparations SET lease_owner=NULL,lease_until=NULL WHERE version=%s",
                       (claim.version,))

    def finish(self, claim, proof_body=None, *, failed=False):
        if not failed or not self.stop_file.exists():
            return super().finish(claim, proof_body, failed=failed)
        with self.store.transaction() as cursor:
            row = self.store._generation(cursor, claim.version, lock=True)
            self._fence(cursor, claim)
            if row["state"] != "PREPARING":
                return
            # The serial child has stopped. Keep the received catalog and retry
            # with a fresh artifact attempt when the next session starts.
            self._release(cursor, claim)


class ContinuousCatalogService(CatalogService):
    def __init__(self, store, build, verify, stop_file):
        super().__init__(store, build, verify)
        self.control = ContinuousCatalogControl(store, stop_file)

    def status_bytes(self, version):
        body = super().status_bytes(version)
        if json.loads(body)["state"] != "FAILED":
            return body
        with self.store.transaction() as cursor:
            cursor.execute("SELECT p.attempts FROM ai_generation_preparations p "
                           "JOIN ai_catalog_generations g USING(version) WHERE p.version=%s "
                           "AND g.state='FAILED' AND g.error_code='CATALOG_PREPARATION_FAILED' "
                           "AND p.lease_owner IS NULL AND p.lease_until IS NULL", (version,))
            row = cursor.fetchone()
        if row and row["attempts"] == 1:
            return body[:-1] + b',"retryable_preparation":true}'
        return body
