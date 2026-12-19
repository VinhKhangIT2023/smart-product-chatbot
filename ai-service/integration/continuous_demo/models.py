"""One-use model cases for a running continuous controller."""
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import threading
from uuid import uuid4

from aiu06.authorization import AI, process_time, require, sha
from aiu07.deployment import Deployment

ROOT = AI / "tmp/continuous-demo"


class ModelWindow:
    def __init__(self, grant):
        self.grant = grant
        self.root = grant.root / "models"
        self.root.mkdir(exist_ok=True)
        self.lock = threading.RLock()

    def available(self):
        try:
            self.grant._window()
            return True
        except (RuntimeError, OSError):
            return False

    def issue(self, phase, generation, proof_sha, operation, attempt=None):
        self.grant._active(need_web=False)
        path = self.root / (uuid4().hex + ".json")
        value = dict(controller_pid=os.getpid(), controller_started=process_time(os.getpid()),
                     manifest=str(self.grant.path), manifest_sha256=self.grant.manifest_sha,
                     phase=phase, generation=generation, proof_sha256=proof_sha, operation=operation,
                     attempt=attempt, until=(datetime.now(timezone.utc)+timedelta(seconds=1800)).isoformat())
        with self.lock, path.open("x", encoding="utf-8") as stream:
            json.dump(value, stream)
        return str(path)

    def claim_minilm(self, generation, proof_sha256):
        path = self.issue("minilm", generation, proof_sha256, "query")
        return dict(serial_grant_path=path, serial_case_sha256=proof_sha256)

    def claim(self, case_sha):
        self.grant._turn()
        path = self.issue("bge", None, case_sha, "query")
        return dict(serial_grant_path=path, serial_case_sha256=case_sha)


def verify_case(path, phase, generation, proof_sha):
    path = Path(path).resolve()
    require(path.is_relative_to(ROOT.resolve()) and path.parent.name == "models",
            "CONTINUOUS_MODEL_CASE_SCOPE")
    value = json.loads(path.read_bytes())
    manifest_path = Path(value["manifest"]).resolve()
    require(manifest_path.parent == path.parent.parent and sha(manifest_path) == value["manifest_sha256"],
            "CONTINUOUS_MODEL_MANIFEST_CHANGED")
    manifest = json.loads(manifest_path.read_bytes())
    until = datetime.fromisoformat(value["until"])
    require(manifest["approved"] is True and manifest["schema"] == "continuous-demo-v1"
            and not (manifest_path.parent/"stop.request").exists()
            and datetime.now(timezone.utc) < until
            and os.getppid() == value["controller_pid"]
            and process_time(os.getppid()) == value["controller_started"]
            and value["phase"] == phase and value["generation"] == generation
            and value["proof_sha256"] == proof_sha, "CONTINUOUS_MODEL_CASE_CHANGED")
    for name, digest in manifest["source_pins"].items():
        require(sha(name) == digest, "CONTINUOUS_MODEL_SOURCE_CHANGED")
    with path.with_suffix(".consumed").open("x", encoding="utf-8") as stream:
        json.dump(dict(pid=os.getpid(), case_sha256=hashlib.sha256(path.read_bytes()).hexdigest()), stream)
    return until, Deployment[manifest["deployment"]], value
