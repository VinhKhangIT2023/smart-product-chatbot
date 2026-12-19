"""Single-host context, turn journal and external rollback fence; no implicit recovery."""
from contextlib import contextmanager, closing
from dataclasses import asdict, dataclass
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import threading
import time
from uuid import uuid4


class ContextError(RuntimeError):
    pass


@dataclass(frozen=True)
class Binding:
    owner_boundary: str
    security_revision: int
    engine_epoch: str
    config_epoch: str
    generation: str
    publication_revision: int

    def digest(self):
        if (not all(isinstance(v, str) and 1 <= len(v) <= 128 for v in
                    (self.owner_boundary, self.engine_epoch, self.config_epoch, self.generation))
                or type(self.security_revision) is not int or self.security_revision < 0
                or type(self.publication_revision) is not int or self.publication_revision < 0):
            raise ContextError('CONTEXT_BINDING_INVALID')
        return hashlib.sha256(json.dumps(asdict(self), sort_keys=True).encode()).hexdigest()


class ContextStore:
    TTL = 86400

    def __init__(self, path, *, create=False, clock=time.time, turn_lease_seconds=120):
        if type(turn_lease_seconds) is not int or turn_lease_seconds not in (120,480):
            raise ContextError('CONTEXT_LEASE_PROFILE_INVALID')
        self.turn_lease_seconds=turn_lease_seconds
        self.path, self.clock = Path(path).resolve(), clock
        self.witness = self.path.with_suffix('.fence')
        self.lockfile = self.path.with_suffix('.lock')
        self._lock = threading.RLock()
        if create:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            if self.path.exists() or self.witness.exists():
                raise ContextError('CONTEXT_ALREADY_EXISTS')
            with self.path.open('xb'): pass
            with closing(sqlite3.connect(self.path)) as db, db:
                db.executescript('''
                    CREATE TABLE meta(id INTEGER PRIMARY KEY CHECK(id=1), epoch TEXT NOT NULL, sequence INTEGER NOT NULL);
                    CREATE TABLE sessions(sid TEXT PRIMARY KEY, binding TEXT NOT NULL, state TEXT NOT NULL,
                        revision INTEGER NOT NULL, expires REAL NOT NULL);
                    CREATE TABLE turns(sid TEXT NOT NULL REFERENCES sessions(sid) ON DELETE CASCADE,
                        tid TEXT NOT NULL, message_hash TEXT NOT NULL, state TEXT NOT NULL,
                        lease REAL NOT NULL, result_hash TEXT, PRIMARY KEY(sid,tid));
                    CREATE UNIQUE INDEX active_turn ON turns(sid) WHERE state IN ('CLAIMED','DISPATCHED','UNKNOWN');
                ''')
                epoch = str(uuid4())
                db.execute('INSERT INTO meta VALUES(1,?,0)', (epoch,))
            self._write_witness(epoch, 0)
        self._identity = self._inspect()

    def _write_witness(self, epoch, sequence):
        temporary = self.witness.with_name(self.witness.name+'.'+str(uuid4()))
        with temporary.open('x', encoding='utf-8') as stream:
            json.dump([epoch, sequence], stream); stream.flush(); os.fsync(stream.fileno())
        os.replace(temporary, self.witness)

    @contextmanager
    def _process_lock(self):
        with self._lock, self.lockfile.open('a+b') as stream:
            stream.seek(0)
            if not stream.read(1): stream.write(b'0'); stream.flush()
            stream.seek(0)
            if os.name == 'nt':
                import msvcrt
                try: msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
                except OSError: raise ContextError('CONTEXT_STORE_BUSY') from None
            else:
                import fcntl
                try: fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
                except OSError: raise ContextError('CONTEXT_STORE_BUSY') from None
            try: yield
            finally:
                stream.seek(0)
                if os.name == 'nt': msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)
                else: fcntl.flock(stream.fileno(), fcntl.LOCK_UN)

    @contextmanager
    def _transaction(self, *, write=False):
        try:
            with self._process_lock():
                if not self.path.is_file() or not self.witness.is_file():
                    raise ContextError('CONTEXT_STORE_MISSING')
                db = sqlite3.connect(self.path.as_uri()+'?mode=rw', uri=True, timeout=1)
                try:
                    db.execute('PRAGMA foreign_keys=ON')
                    db.execute('BEGIN IMMEDIATE' if write else 'BEGIN')
                    identity = db.execute('SELECT epoch,sequence FROM meta WHERE id=1').fetchone()
                    if identity is None or list(identity) != json.loads(self.witness.read_text()):
                        raise ContextError('CONTEXT_ROLLBACK_OR_CRASH_FENCE')
                    if hasattr(self, '_identity') and identity[0] != self._identity:
                        raise ContextError('CONTEXT_STORE_REPLACED')
                    yield db
                    if write:
                        db.execute('UPDATE meta SET sequence=sequence+1 WHERE id=1')
                        db.commit()
                        # Crash here fails closed on next access. Never infer
                        # that a provider dispatch/context commit did not happen.
                        self._write_witness(identity[0], identity[1]+1)
                    else: db.rollback()
                except BaseException:
                    db.rollback(); raise
                finally: db.close()
        except (sqlite3.Error, OSError, ValueError, TypeError):
            raise ContextError('CONTEXT_STORE_UNAVAILABLE') from None

    def _inspect(self):
        with self._transaction() as db:
            if db.execute('PRAGMA quick_check').fetchone() != ('ok',):
                raise ContextError('CONTEXT_STORE_CORRUPT')
            return db.execute('SELECT epoch FROM meta WHERE id=1').fetchone()[0]

    @staticmethod
    def _encode(state):
        body = json.dumps(state, ensure_ascii=False, separators=(',', ':'), allow_nan=False)
        if len(body.encode()) > 65536: raise ContextError('CONTEXT_STATE_TOO_LARGE')
        return body

    def create_session(self, binding, state):
        sid = str(uuid4())
        with self._transaction(write=True) as db:
            db.execute('INSERT INTO sessions VALUES(?,?,?,0,?)',
                       (sid, binding.digest(), self._encode(state), self.clock()+self.TTL))
        return sid

    def _session(self, db, sid, binding):
        row = db.execute('SELECT binding,state,revision,expires FROM sessions WHERE sid=?', (sid,)).fetchone()
        if row is None or row[0] != binding.digest() or row[3] <= self.clock():
            raise ContextError('CONTEXT_LOST')
        return json.loads(row[1]), row[2]

    def load(self, sid, binding):
        with self._transaction() as db: return self._session(db, sid, binding)

    def claim(self, sid, binding, tid, message_hash):
        with self._transaction(write=True) as db:
            state, revision = self._session(db, sid, binding)
            old = db.execute('SELECT message_hash,state FROM turns WHERE sid=? AND tid=?', (sid, tid)).fetchone()
            if old:
                if old[0] != message_hash: raise ContextError('TURN_CONFLICT')
                raise ContextError('TURN_ALREADY_'+old[1])
            if db.execute("SELECT 1 FROM turns WHERE sid=? AND state IN ('CLAIMED','DISPATCHED','UNKNOWN')", (sid,)).fetchone():
                raise ContextError('CONTEXT_BUSY_OR_UNKNOWN')
            db.execute("INSERT INTO turns VALUES(?,?,?,'CLAIMED',?,NULL)", (sid,tid,message_hash,self.clock()+self.turn_lease_seconds))
            db.execute('UPDATE sessions SET expires=? WHERE sid=?', (self.clock()+self.TTL,sid))
            return state, revision

    def dispatched(self, sid, tid):
        with self._transaction(write=True) as db:
            n = db.execute("UPDATE turns SET state='DISPATCHED' WHERE sid=? AND tid=? AND state IN ('CLAIMED','DISPATCHED') AND lease>?", (sid,tid,self.clock())).rowcount
            if n != 1: raise ContextError('TURN_DISPATCH_FENCE')

    def finish(self, sid, binding, tid, revision, *, outcome, state=None, result_hash=None):
        if outcome not in ('COMMITTED','FAILED','REJECTED','UNKNOWN'): raise ContextError('TURN_OUTCOME_INVALID')
        with self._transaction(write=True) as db:
            _, current = self._session(db,sid,binding)
            turn = db.execute('SELECT state,lease FROM turns WHERE sid=? AND tid=?', (sid,tid)).fetchone()
            if current != revision or not turn or turn[0] not in ('CLAIMED','DISPATCHED') or turn[1] <= self.clock():
                raise ContextError('TURN_COMMIT_FENCE')
            if outcome == 'COMMITTED':
                db.execute('UPDATE sessions SET state=?,revision=revision+1,expires=? WHERE sid=?',
                           (self._encode(state),self.clock()+self.TTL,sid))
            db.execute('UPDATE turns SET state=?,result_hash=? WHERE sid=? AND tid=?', (outcome,result_hash,sid,tid))

    def cleanup(self):
        with self._transaction(write=True) as db:
            db.execute("UPDATE turns SET state='UNKNOWN' WHERE state IN ('CLAIMED','DISPATCHED') AND lease<=?", (self.clock(),))
            return db.execute('DELETE FROM sessions WHERE expires<=?', (self.clock(),)).rowcount


class CleanupWorker:
    def __init__(self, store, *, interval=60):
        self.store, self.interval = store, interval
        self._stop = threading.Event()
        self._thread = None
        self.error = None

    def start(self):
        if self._thread and self._thread.is_alive(): raise ContextError('CLEANUP_ALREADY_RUNNING')
        self._stop.clear(); self.error = None
        def run():
            while not self._stop.is_set():
                try: self.store.cleanup()
                except ContextError as exc: self.error = str(exc); return
                if self._stop.wait(self.interval): return
        self._thread = threading.Thread(target=run,name='aiu04-context-cleanup',daemon=False)
        self._thread.start()

    def status(self):
        return dict(running=bool(self._thread and self._thread.is_alive()),safe_error=self.error)

    def stop(self):
        self._stop.set()
        if self._thread:
            self._thread.join(timeout=5)
            if self._thread.is_alive(): raise ContextError('CLEANUP_STOP_TIMEOUT')
