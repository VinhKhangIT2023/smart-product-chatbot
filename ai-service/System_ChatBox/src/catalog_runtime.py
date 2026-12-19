"""Artifact callbacks used by the internal lifecycle, with no model autoload."""
from threading import RLock

from .catalog_artifacts import MODEL_VERSION, artifact_path, build_artifact, verify_artifact
from .catalog_validation import require
from .catalog_control import CatalogControl


class CatalogArtifacts:
    def __init__(self, root, store, model, *, reuse=None):
        self.root = root
        self.store = store
        self.model = model
        self.reuse = reuse
        self._model_lock = RLock()

    def encode(self, *args, **kwargs):
        # Matching and background preparation share the verified model.
        with self._model_lock:
            return self.model.encode(*args, **kwargs)

    def build(self, version, attempt, manifest, products):
        with self._model_lock:
            collection = self.reuse(products) if self.reuse is not None else self._previous_products()
            path, _ = build_artifact(self.root, version, manifest, products, self.model,
                                     baseline_product_collection=collection,
                                     baseline_model_version=MODEL_VERSION if collection is not None else None,
                                     attempt=attempt)
            return (path / 'proof.json').read_bytes()

    def _previous_products(self):
        """Reuse exact-text vectors only after full verification of this DB's previous active artifact.

        The new collection still receives fresh generation metadata, VND, ID coverage and proofs.
        build_collection re-encodes every missing ID or changed document; categories are rebuilt.
        """
        control = CatalogControl(self.store)
        previous = control.pointer()['active_version']
        if previous is None:
            return None
        record, attempt = control.proof_record(previous)
        self.verify(previous, attempt, record['proof_body'])
        import chromadb
        from chromadb.config import Settings
        client = chromadb.PersistentClient(path=str(artifact_path(self.root, previous, attempt) / 'products'),
                                          settings=Settings(anonymized_telemetry=False, allow_reset=False))
        return client.get_collection(name='products', embedding_function=None)

    def verify(self, version, attempt, proof_body):
        with self._model_lock:
            path = artifact_path(self.root, version, attempt)
            require((path / 'proof.json').is_file() and (path / 'proof.json').read_bytes() == proof_body,
                    'CATALOG_PROOF_FILE_CHANGED')
            manifest, products = self.store.snapshot(version)
            verify_artifact(self.root, version, attempt, manifest, products, self.model)
