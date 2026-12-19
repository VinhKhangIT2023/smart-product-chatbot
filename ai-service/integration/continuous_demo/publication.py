"""Resolve a serial ranker against the catalog currently published by AI."""
from threading import RLock

from aiu03.query import GenerationQuery
from aiu04.context import ContextError
from aiu06.serial_product import SerialProduct


class ActivePublication:
    def __init__(self, control, store, artifacts):
        self.control = control
        self.store = store
        self.artifacts = artifacts
        self.lock = RLock()
        self.active = None

    def current(self):
        with self.lock:
            pointer = self.control.pointer()
            version = pointer["active_version"]
            if not version:
                raise ContextError("CATALOG_PUBLICATION_UNAVAILABLE")
            if self.active is not None and self.active[0] == pointer:
                return self.active

            # Drop the old query before loading a new catalog. Requests that
            # already hold it still need to pass the pointer fence.
            self.active = None
            record, attempt = self.control.proof_record(version)
            if record["state"] != "ACTIVE" or record["manifest_sha256"] != pointer["manifest_sha256"]:
                raise ContextError("CATALOG_PUBLICATION_CHANGED")
            query = GenerationQuery.from_store(self.store, version, pointer["manifest_sha256"], None)
            ranker = SerialProduct(query, self.artifacts, attempt, bytes(record["proof_body"]))
            query.resolve_categories = ranker.resolve_categories
            if self.control.pointer() != pointer:
                raise ContextError("CATALOG_PUBLICATION_CHANGED")
            self.active = (pointer, ranker)
            return self.active

    def matches(self, binding, pointer):
        return (binding.generation == pointer["active_version"]
                and binding.publication_revision == pointer["revision"]
                and self.control.pointer() == pointer)
