"""Authorization for the explicitly started daily demo, with SQL owner binding."""
from contextvars import ContextVar
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import sqlite3
from contextlib import closing
from threading import RLock

from aiu06.authorization import LiveGrant, LEDGER, BOUNDS, CEILINGS, INPUT_BYTES, amount, require, sha
from aiu07.deployment import Deployment


class ContinuousGrant(LiveGrant):
    MAX_CALLS = 2**31-1
    MAX_METADATA = 2**31-1

    def __init__(self, path, web_password, context, *, clock=lambda: datetime.now(timezone.utc)):
        self.path = Path(path).resolve()
        self.root = self.path.parent
        from .models import ROOT
        require(self.root.parent == ROOT.resolve() and self.path.name == "manifest.json",
                "CONTINUOUS_APPROVAL_ROOT")
        self.manifest = json.loads(self.path.read_bytes())
        self.manifest_sha = sha(self.path)
        self._approved_sha = self.manifest_sha
        self.clock = clock
        self.context = Path(context).resolve()
        self.web_password = web_password
        self.deployment = Deployment[self.manifest["deployment"]]
        require(self.manifest["schema"] == "continuous-demo-v1"
                and self.manifest["approved"] is True
                and self.manifest["daily_messages"] == 100
                and self.manifest["timezone"] == "Asia/Ho_Chi_Minh"
                and Path(self.manifest["ledger_path"]).resolve() == LEDGER.resolve()
                and self.context == self.deployment.context_path.resolve(),
                "CONTINUOUS_APPROVAL_REQUIRED")
        self._context = ContextVar("continuous_demo_turn", default=None)
        self._lock = RLock()
        self.posts = self.metadata_gets = 0
        self.pid = os.getpid()
        self.evidence = None

    def _window(self):
        self()
        require(os.getpid() == self.pid and sha(self.path) == self.manifest_sha
                and not (self.root / "stop.request").exists(), "CONTINUOUS_STOPPED_OR_CHANGED")

    def _active(self, *, need_web=True):
        self._window()
        for name, digest in self.manifest["source_pins"].items():
            require(sha(Path(name)) == digest, "CONTINUOUS_SOURCE_CHANGED")
        require(self.evidence is not None, "CONTINUOUS_EVIDENCE_REQUIRED")

    def _owner(self, binding, sid, tid=None, message_hash=None):
        db = self.deployment.connect("web", self.web_password)
        try:
            with db.cursor() as cursor:
                cursor.execute("SET TRANSACTION READ ONLY")
                cursor.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT")
                cursor.execute("SELECT ai_binding_json FROM conversations WHERE ai_session_id=%s AND state='ACTIVE'", (sid,))
                rows = cursor.fetchall()
                expected = dict(owner_boundary=binding.owner_boundary, security_revision=binding.security_revision,
                                engine_epoch=binding.engine_epoch, config_epoch=binding.config_epoch,
                                catalog_version=binding.generation, publication_revision=binding.publication_revision)
                require(len(rows) == 1 and json.loads(rows[0][0]) == expected, "CONTINUOUS_OWNER_BINDING")
                if tid is not None:
                    cursor.execute("SELECT t.input_hash FROM chat_turns t JOIN conversations c ON c.id=t.conversation_id "
                                   "WHERE c.ai_session_id=%s AND t.client_turn_id=%s AND t.status='PROCESSING'", (sid, tid))
                    require(cursor.fetchall() == ((message_hash,),), "CONTINUOUS_WEB_CLAIM_REQUIRED")
        finally:
            db.rollback()
            db.close()

    def authorize_resources(self, binding, sid):
        self._active()
        self._owner(binding, sid)

    def authorize_turn(self, binding, sid, tid, message, modes, phases):
        require(self._context.get() is None, "LIVE_SCOPE_ALREADY_ACTIVE")
        require(tuple(phases) in ((), ("extraction", "verifier"), ("verifier",))
                and set(modes) <= {"FIXED_VND", "USD_DERIVED"} and len(modes) > 0,
                "CONTINUOUS_TURN_INVALID")
        self._active()
        digest = hashlib.sha256(message.encode()).hexdigest()
        self._owner(binding, sid, tid, digest)
        with closing(sqlite3.connect(self.context.as_uri()+"?mode=ro", uri=True)) as db:
            row = db.execute("SELECT state,message_hash FROM turns WHERE sid=? AND tid=?", (sid, tid)).fetchone()
        require(row == ("CLAIMED", digest), "CONTINUOUS_CONTEXT_CLAIM_REQUIRED")
        self._context.set(dict(kind="turn", sid=sid, case=dict(
            turn_id=tid, message_sha256=digest, phases=list(phases)), ids={}, posted=set(), rid=None))

    def authorize_reserve(self, db, specs, summary):
        state = self._turn()
        require(amount(summary['unresolved_reserved_usd']) == 0, 'LIVE_LEDGER_DRAIN_REQUIRED')
        require([s.phase for s in specs] == state["case"]["phases"] and not state["ids"],
                "LIVE_RESERVATION_PLAN_CHANGED")
        require(all(s.output_tokens == CEILINGS[s.phase] and s.input_bytes == INPUT_BYTES[s.phase]
                    and amount(s.synthetic_bound) == BOUNDS[s.phase] for s in specs),
                "LIVE_CALL_BOUNDS_CHANGED")

    def bind_reservation(self, db, branch, ids):
        super().bind_reservation(db, branch, ids)
        db.executemany("INSERT INTO continuous_reservations VALUES(?)", [(value,) for value in ids.values()])

    def authorize_dispatch(self, db, rid, summary):
        state = self._turn()
        require(amount(summary['unresolved_reserved_usd']) == 0, 'LIVE_LEDGER_DRAIN_REQUIRED')
        require(rid in state["ids"].values(), "LIVE_DISPATCH_OUTSIDE_CASE")
        state["rid"] = rid
