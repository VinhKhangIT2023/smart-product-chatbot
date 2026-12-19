"""Low-memory phase ownership and bounded IPC. No model imports or autostart.

This is an internal staging primitive, not the resident BGE HTTP capability.
"""
from contextlib import contextmanager
import hashlib
import json
import math
import os
from pathlib import Path
import queue
import secrets
import subprocess
import sys
import threading
import time

from aiu04.guard import GuardError

MAX_FRAME = 2 * 1024 * 1024


def phase_spawn_allowed(executable,argv,cwd,entry,root):
    """Compare the exact reviewed invocation, including Windows' audit form.

    CPython Windows audits after list2cmdline and may keep executable=None.
    Reconstruct the one allowed command instead of parsing an arbitrary shell
    string or treating a command-line substring as ownership.
    """
    if cwd is None:return False
    path=Path(cwd).resolve()
    if not path.is_relative_to(Path(root).resolve()) or path.name not in ('minilm','bge'):return False
    if executable is not None and Path(executable).resolve()!=Path(sys._base_executable).resolve():return False
    expected=[sys._base_executable,'-I','-S','-B',str(Path(entry).resolve()),'--phase',path.name,'--run',str(path)]
    return argv==subprocess.list2cmdline(expected) if isinstance(argv,str) else argv==expected


class SerialError(GuardError):
    pass


def require(condition, code):
    if not condition:
        raise SerialError(code)


def strict_frame(raw):
    def pairs(items):
        result = {}
        for key, value in items:
            require(key not in result, 'SERIAL_DUPLICATE_FIELD')
            result[key] = value
        return result
    require(isinstance(raw, bytes) and 0 < len(raw) <= MAX_FRAME, 'SERIAL_FRAME_BOUND')
    def finite_number(value):
        result = float(value)
        require(math.isfinite(result), 'SERIAL_NONFINITE')
        return result
    try:
        value = json.loads(raw.decode('utf-8'), object_pairs_hook=pairs,
                           parse_float=finite_number,
                           parse_constant=lambda _: (_ for _ in ()).throw(SerialError('SERIAL_NONFINITE')))
    except (ValueError, UnicodeError):
        raise SerialError('SERIAL_FRAME_INVALID') from None
    return value


@contextmanager
def capacity_slot(path):
    """One slot shared by independent staging processes, not just threads."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    require(not Path(str(path) + '.blocked').exists(), 'SERIAL_CLEANUP_INSPECTION_REQUIRED')
    with path.open('a+b') as stream:
        # Reading a byte already locked by another Windows handle raises
        # PermissionError before locking(). Inspect length without reading it.
        if os.fstat(stream.fileno()).st_size == 0:
            try:
                stream.write(b'0'); stream.flush()
            except OSError:
                raise SerialError('SERIAL_CAPACITY_BUSY') from None
        stream.seek(0)
        if os.name == 'nt':
            import msvcrt
            try:
                msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
            except OSError:
                raise SerialError('SERIAL_CAPACITY_BUSY') from None
        else:
            import fcntl
            try:
                fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError:
                raise SerialError('SERIAL_CAPACITY_BUSY') from None
        try:
            require(not Path(str(path) + '.blocked').exists(), 'SERIAL_CLEANUP_INSPECTION_REQUIRED')
            yield
        finally:
            stream.seek(0)
            if os.name == 'nt':
                msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                fcntl.flock(stream.fileno(), fcntl.LOCK_UN)


class PhaseProcess:
    """Own a direct base-interpreter process, avoiding a venv launcher orphan."""
    def __init__(self, entry, phase, root, deadline, startup):
        require(phase in ('minilm', 'bge'), 'SERIAL_PHASE_INVALID')
        require(math.isfinite(deadline) and deadline > time.monotonic(), 'SERIAL_DEADLINE')
        self.phase, self.deadline, self.sequence = phase, deadline, 0
        self.nonce = secrets.token_hex(32)
        self.root = Path(root)
        self.root.mkdir(parents=True, exist_ok=False)
        self.frames = queue.Queue(maxsize=1)
        self.closed = False
        self.pid = None
        self.writer = None
        keep = {k: v for k, v in os.environ.items() if k.upper() in {
            'SYSTEMROOT', 'WINDIR', 'COMSPEC', 'PATHEXT', 'NUMBER_OF_PROCESSORS',
            'PROCESSOR_ARCHITECTURE', 'PROCESSOR_IDENTIFIER'}}
        keep.update(TEMP=str(self.root), TMP=str(self.root), USERPROFILE=str(self.root), HF_HOME=str(self.root),
                    HF_HUB_OFFLINE='1', TRANSFORMERS_OFFLINE='1', PYTHON_DOTENV_DISABLED='1',
                    TOKENIZERS_PARALLELISM='false', ANONYMIZED_TELEMETRY='False', OMP_NUM_THREADS='2', MKL_NUM_THREADS='2')
        self.error_log = (self.root / 'stderr.log').open('xb')
        try:
            # -S prevents base/user site startup; the reviewed child explicitly
            # adds only the existing pinned venv site-packages before models.
            self.process = subprocess.Popen([sys._base_executable, '-I', '-S', '-B', str(Path(entry).resolve()),
                '--phase', phase, '--run', str(self.root.resolve())], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                stderr=self.error_log, env=keep, cwd=self.root,
                creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
            self.pid = self.process.pid
        except BaseException:
            self.error_log.close()
            raise
        def receive():
            def deliver(value):
                try:
                    self.frames.put_nowait(value)
                    return True
                except queue.Full:
                    return False
            try:
                while True:
                    raw = self.process.stdout.readline(MAX_FRAME + 1)
                    if not raw:
                        deliver(SerialError('SERIAL_CHILD_EOF')); return
                    if len(raw) > MAX_FRAME or not raw.endswith(b'\n'):
                        deliver(SerialError('SERIAL_FRAME_BOUND')); return
                    if not deliver(raw):
                        return
            except Exception:
                deliver(SerialError('SERIAL_PIPE_UNAVAILABLE'))
        self.reader = threading.Thread(target=receive, name='serial-' + phase + '-reader', daemon=True)
        self.reader.start()
        try:
            self.call('start', dict(startup, nonce=self.nonce, deadline=deadline))
        except BaseException:
            try:
                self.close()
            except BaseException:
                error = SerialError('SERIAL_CLEANUP_UNCERTAIN')
                error.owned_pid = self.pid
                raise error from None
            raise

    def call(self, operation, payload):
        require(not self.closed and self.process.poll() is None, 'SERIAL_CHILD_NOT_RUNNING')
        require(time.monotonic() < self.deadline, 'SERIAL_DEADLINE')
        self.sequence += 1
        request = dict(nonce=self.nonce, sequence=self.sequence, operation=operation, payload=payload)
        raw = json.dumps(request, ensure_ascii=False, allow_nan=False, separators=(',', ':')).encode('utf-8') + b'\n'
        require(len(raw) <= MAX_FRAME, 'SERIAL_FRAME_BOUND')
        try:
            write_error = []
            def send():
                try:
                    self.process.stdin.write(raw); self.process.stdin.flush()
                except (OSError, ValueError):
                    write_error.append(True)
            self.writer = threading.Thread(target=send, name='serial-' + self.phase + '-writer', daemon=True)
            self.writer.start()
            self.writer.join(timeout=max(0, self.deadline-time.monotonic()))
            require(not self.writer.is_alive(), 'SERIAL_DEADLINE')
            require(not write_error, 'SERIAL_PIPE_UNAVAILABLE')
            remaining = self.deadline - time.monotonic()
            require(remaining > 0, 'SERIAL_DEADLINE')
            response = self.frames.get(timeout=remaining)
        except queue.Empty:
            raise SerialError('SERIAL_DEADLINE') from None
        except (OSError, ValueError):
            raise SerialError('SERIAL_PIPE_UNAVAILABLE') from None
        if isinstance(response, Exception):
            raise response
        value = strict_frame(response)
        require(isinstance(value, dict) and set(value) == {'nonce', 'sequence', 'phase', 'ok', 'payload'} and
                value['nonce'] == self.nonce and type(value['sequence']) is int and value['sequence'] == self.sequence and
                value['phase'] == self.phase and type(value['ok']) is bool, 'SERIAL_RESPONSE_BINDING')
        require(time.monotonic() < self.deadline, 'SERIAL_DEADLINE')
        if not value['ok']:
            code = value['payload']
            require(isinstance(code, str) and 0 < len(code) <= 80 and code.replace('_', '').isalnum() and code.isupper(),
                    'SERIAL_CHILD_ERROR_INVALID')
            raise SerialError(code)
        return value['payload']

    def close(self):
        if self.closed:
            return
        try:
            # EOF is the normal stop; a stuck/erroring kernel is terminated by
            # its original process handle only. Never kill by name or port.
            if self.writer is not None and self.writer.is_alive() and self.process.poll() is None:
                self.process.terminate()
                self.process.wait(timeout=5)
                self.writer.join(timeout=2)
                require(not self.writer.is_alive(), 'SERIAL_WRITER_NOT_REAPED')
            self.process.stdin.close()
            try:
                self.process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                self.process.terminate()
                try:
                    self.process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    raise SerialError('SERIAL_CHILD_NOT_REAPED') from None
            self.reader.join(timeout=2)
            require(not self.reader.is_alive(), 'SERIAL_READER_NOT_REAPED')
            self.process.stdout.close()
            self.closed = True
        finally:
            self.error_log.close()


class SerialTurn:
    """One request: retrieval phase -> confirmed exit -> score phase -> exit."""
    def __init__(self, entry, root, deadline, startup, *, authorize_bge=None, authorize_minilm=None, phase_factory=PhaseProcess):
        self.entry, self.root, self.deadline, self.startup = entry, Path(root), deadline, startup
        self.authorize_bge, self.phase_factory = authorize_bge, phase_factory
        if authorize_minilm is not None:
            from aiu07.model_window import SessionModelWindow
            from continuous_demo.models import ModelWindow
            require(type(authorize_minilm) in (SessionModelWindow,ModelWindow) and
                    (authorize_bge is None or authorize_bge is authorize_minilm), 'SESSION_MODEL_CONCRETE_WINDOW_REQUIRED')
        self.authorize_minilm = authorize_minilm
        self.child = None
        self.bge_startup = None
        self.state = 'RETRIEVAL'
        self.events = []

    def _start(self, phase):
        require(self.child is None, 'SERIAL_PHASE_OVERLAP')
        require(time.monotonic() < self.deadline, 'SERIAL_DEADLINE')
        began = time.monotonic()
        startup = self.startup if phase == 'minilm' else self.bge_startup
        if phase == 'minilm' and self.authorize_minilm is not None:
            claim = self.authorize_minilm.claim_minilm(startup['generation'], startup['proof_sha256'])
            startup = dict(startup, session_model_case_path=claim['serial_grant_path'],
                           session_model_case_sha256=claim['serial_case_sha256'])
        self.child = self.phase_factory(self.entry, phase, self.root / phase, self.deadline, startup)
        self.events.append(dict(event='STARTED', phase=phase, pid=self.child.pid, seconds=time.monotonic()-began))

    def _stop(self):
        if self.child is None:
            return
        child = self.child
        child.close()  # Leave ownership/state intact if reap is uncertain.
        self.events.append(dict(event='REAPED', phase=child.phase, pid=child.pid))
        self.child = None

    def retrieval(self, operation, payload):
        require(self.state == 'RETRIEVAL' and operation in ('resolve', 'rrf', 'probe', 'stats', 'build_result'), 'SERIAL_PHASE_ORDER')
        if self.child is None:
            self._start('minilm')
        try:
            return self.child.call(operation, payload)
        except BaseException:
            self.state = 'FAILED'
            self._stop()
            raise

    def score(self, query, ids, documents, *, top_k=12):
        require(type(top_k) is int and 1 <= top_k <= 12, 'SERIAL_SCORE_INPUT')
        values=self.score_values(query,ids,documents)
        return [ids[i] for i in sorted(range(len(ids)),key=lambda i:(-values[i],ids[i]))[:top_k]]

    def score_values(self, query, ids, documents):
        require(self.state == 'RETRIEVAL', 'SERIAL_PHASE_ORDER')
        require(isinstance(ids, list) and 0 < len(ids) <= 16 and
                all(isinstance(value, str) and 0 < len(value) <= 64 for value in ids) and len(set(ids)) == len(ids) and
                isinstance(documents, list) and len(documents) == len(ids), 'SERIAL_SCORE_INPUT')
        require(isinstance(query, str) and 0 < len(query) <= 2000 and
                all(isinstance(doc, str) and 0 < len(doc) <= 6000 for doc in documents), 'SERIAL_SCORE_INPUT')
        self._stop()
        self.state = 'SCORING'
        require(self.authorize_bge is not None, 'SERIAL_BGE_WINDOW_REQUIRED')
        # A concrete grant must claim this exact input before any BGE import.
        case_sha = hashlib.sha256(json.dumps(dict(query=query, ids=ids, documents=documents),
            ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
        self.bge_startup = self.authorize_bge.claim(case_sha)
        require(isinstance(self.bge_startup, dict), 'SERIAL_BGE_GRANT_INVALID')
        try:
            self._start('bge')
            values = self.child.call('score', dict(query=query, ids=ids, documents=documents,
                timeout=min(40, self.deadline-time.monotonic())))
            require(isinstance(values, list) and len(values) == len(ids) and
                    all(type(value) in (int, float) and math.isfinite(value) for value in values), 'SERIAL_SCORE_INVALID')
            require(time.monotonic() < self.deadline, 'SERIAL_DEADLINE')
            return values
        finally:
            self._stop()
            self.state = 'SCORED'

    def close(self):
        self._stop()
        self.state = 'CLOSED'


@contextmanager
def serial_turn(entry, root, deadline, startup, *, slot, authorize_bge=None, authorize_minilm=None, phase_factory=PhaseProcess):
    with capacity_slot(slot):
        turn = SerialTurn(entry, root, deadline, startup, authorize_bge=authorize_bge,
                          authorize_minilm=authorize_minilm, phase_factory=phase_factory)
        try:
            try:
                yield turn
            finally:
                turn.close()
        except BaseException as exc:
            if turn.child is not None or getattr(exc, 'owned_pid', None) is not None:
                marker = Path(str(slot) + '.blocked')
                with marker.open('x', encoding='utf-8') as stream:
                    json.dump(dict(code='SERIAL_CLEANUP_INSPECTION_REQUIRED',
                        pid=turn.child.pid if turn.child is not None else exc.owned_pid), stream)
            raise
