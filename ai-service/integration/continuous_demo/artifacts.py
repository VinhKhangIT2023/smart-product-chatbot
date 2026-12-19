"""Serial proof construction under the continuous controller's model cases."""
import hashlib
import json
import math
from pathlib import Path
import threading
import time

from aiu06.serial_identity import identity, canonical
from aiu06.serial_product import SerialArtifacts, artifact_path, files, ENTRY, SLOT
from aiu06.serial_runtime import PhaseProcess, capacity_slot, require


class ContinuousArtifacts(SerialArtifacts):
    def __init__(self, store, password, window):
        self.store, self.password, self.window = store, password, window
        self.deployment = window.grant.deployment
        self.pin = identity()
        self.verified = {}
        self.lock = threading.RLock()
        self.initial = window.grant.manifest["initial_catalog"]

    def phase(self, phase, operation, version, proof_sha, extra, call):
        case = self.window.issue(phase, version, proof_sha, operation, extra.get("attempt"))
        startup = dict(extra, generation=version, proof_sha256=proof_sha,
                       maintenance_operation=operation, continuous_model_case_path=case)
        child = PhaseProcess(ENTRY, phase, self._root()/phase, time.monotonic()+1800, startup)
        try:
            return child.call(*call)
        finally:
            try:
                child.close()
            except BaseException:
                marker = Path(str(SLOT)+".blocked")
                if not marker.exists():
                    marker.write_text(json.dumps(dict(pid=child.pid, code="CONTINUOUS_MODEL_REAP_REQUIRED")))
                raise

    def verify(self, version, attempt, body):
        if version != self.initial["version"]:
            return super().verify(version, attempt, body)
        require(hashlib.sha256(body).hexdigest() == self.initial["proof_sha256"],
                "CONTINUOUS_INITIAL_PROOF_CHANGED")
        key = (version, attempt, hashlib.sha256(body).hexdigest())
        with self.lock:
            path = artifact_path(version, attempt, deployment=self.deployment)
            before = files(path)
            if key not in self.verified:
                with capacity_slot(SLOT):
                    result = self.phase("minilm", "verify-parent", version, key[2],
                                        dict(password=self.password), ("build_result", {}))
                require(result == dict(parent_verified=True, files=before) and files(path) == before,
                        "CONTINUOUS_INITIAL_FILES_CHANGED")
                self.verified[key] = before
            require(self.verified[key] == before, "CONTINUOUS_INITIAL_FILES_CHANGED")
        return json.loads(body)

    def build(self, version, attempt, manifest, products):
        with self.lock, capacity_slot(SLOT):
            from src.catalog_control import CatalogControl
            control = CatalogControl(self.store)
            parent = control.pointer()["active_version"]
            require(manifest.parent_version == parent, "CONTINUOUS_REPRICE_PARENT_CHANGED")
            record, _ = control.proof_record(parent)
            parent_sha = hashlib.sha256(record["proof_body"]).hexdigest()
            base = self.phase("minilm", "build-repriced", version, parent_sha,
                              dict(password=self.password, attempt=attempt), ("build_result", {}))
            base_body = base["base_body"].encode()
            proof = json.loads(base_body)
            require((proof["version"], proof["manifest_sha256"], proof["job_id"])
                    == (version, manifest.sha256, manifest.job_id), "SERIAL_BUILD_IDENTITY")
            require(bool(base["ids"]), "CONTINUOUS_EMPTY_CATALOG")
            case = dict(query="coffee mug", ids=base["ids"], documents=base["documents"])
            case_sha = hashlib.sha256(json.dumps(case, ensure_ascii=False, sort_keys=True,
                                                 separators=(",", ":")).encode()).hexdigest()
            values = self.phase("bge", "attest", version, case_sha,
                                dict(serial_grant_path="continuous-authorized", serial_case_sha256=case_sha),
                                ("score", dict(case, timeout=40)))
        require(len(values) == len(base["ids"]) and all(type(v) in (int, float) and math.isfinite(v) for v in values),
                "SERIAL_SCORE_INVALID")
        proof.update(proof_schema_version="catalog-proof-v3",
                     base_retrieval_proof_sha256=hashlib.sha256(base_body).hexdigest(),
                     reranker=dict(self.pin, ref=f"catalog:{version}/{attempt}/reranker", full_readback="PASS",
                         query=dict(outcome="PASS", ids=base["ids"], scores=[format(v, ".17g") for v in values],
                                    order=[base["ids"][i] for i in sorted(range(len(values)),
                                           key=lambda i: (-values[i], base["ids"][i]))])))
        path = artifact_path(version, attempt, deployment=self.deployment)
        require(files(path) == base["files"] and (path/"retrieval-proof.json").read_bytes() == base_body,
                "SERIAL_BUILD_FILES_CHANGED")
        with (path/"retrieval-proof-v3.json").open("xb") as stream:
            stream.write(canonical(proof))
        body = (path/"retrieval-proof-v3.json").read_bytes()
        self.verified[(version, attempt, hashlib.sha256(body).hexdigest())] = files(path)
        super().verify(version, attempt, body)
        return body
