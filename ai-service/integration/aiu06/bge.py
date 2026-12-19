"""Offline FP32 ONNX BGE. Explicit serial child admission; no retry or fallback."""
import ctypes
import hashlib
import json
import math
from pathlib import Path
from threading import Lock
import time

MIN_AVAILABLE_RAM = 4 * 1024 ** 3
PRE_WEIGHTS_RAM = 3 * 1024 ** 3
HOST_RAM_FLOOR = 1024 ** 3
PROCESS_COMMIT_LIMIT = 3 * 1024 ** 3
RUNTIME_VERSION = '1.31.0'
GRAPH_ROOT = Path(__file__).resolve().parents[2] / 'tmp/aiu-staging/aiu06/onnx-export01/graph'
GRAPH_FILES = json.loads((Path(__file__).parent / 'bge-onnx-files.json').read_bytes())['files']
CONFIG = dict(device='cpu', dtype='float32', batch_size=2, max_length=384, threads=6)
MAX_DOCUMENTS = 16  # B10-A laptop profile; original top64 failures stay historical.


class BgeError(RuntimeError):
    pass


def available_ram():
    class Memory(ctypes.Structure):
        _fields_ = [('length', ctypes.c_ulong), ('load', ctypes.c_ulong)] + [
            (name, ctypes.c_ulonglong) for name in ('total', 'available', 'page_total', 'page_available', 'virtual_total', 'virtual_available', 'extended')]
    state = Memory()
    state.length = ctypes.sizeof(state)
    if not ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(state)):
        raise BgeError('RAM_QUERY_FAILED')
    return state.available


def resource_gate(free_bytes, *, phase='PRE_IMPORTS', serial=False):
    if type(serial) is not bool:raise BgeError('BGE_MEMORY_PROFILE_INVALID')
    if phase not in ('PRE_IMPORTS', 'PRE_WEIGHTS'):
        raise BgeError('BGE_MEMORY_PHASE_INVALID')
    minimum = PRE_WEIGHTS_RAM if serial or phase == 'PRE_WEIGHTS' else MIN_AVAILABLE_RAM
    if type(free_bytes) is not int or free_bytes < minimum:
        raise BgeError('BGE_AVAILABLE_RAM_BELOW_' + phase + '_BUDGET')


def verify_graph_files():
    if set(GRAPH_FILES) != {'bge-fp32.onnx', 'bge-fp32.onnx.data'}:
        raise BgeError('BGE_GRAPH_FILE_COVERAGE')
    for name, expected in GRAPH_FILES.items():
        path = GRAPH_ROOT / name
        if path.resolve().parent != GRAPH_ROOT.resolve() or path.stat().st_size != expected['bytes']:
            raise BgeError('BGE_GRAPH_SIZE_OR_PATH_CHANGED')
        with path.open('rb') as stream:
            if hashlib.file_digest(stream, 'sha256').hexdigest() != expected['sha256']:
                raise BgeError('BGE_GRAPH_HASH_CHANGED')


def validate_input(query, documents, timeout):
    if not isinstance(query, str) or not 1 <= len(query) <= 2000:
        raise BgeError('BGE_QUERY_INVALID')
    if not isinstance(documents, list) or not 1 <= len(documents) <= MAX_DOCUMENTS or any(
            not isinstance(doc, str) or not 1 <= len(doc) <= 6000 for doc in documents):
        raise BgeError('BGE_DOCUMENT_BOUND')
    if type(timeout) not in (int, float) or not math.isfinite(timeout) or timeout <= 0:
        raise BgeError('BGE_DEADLINE_INVALID')


class LocalBge:
    def __init__(self):
        self._ready = False
        self._loaded = False
        self._lock = Lock()

    def load(self, root, verify_files, *, serial=False):
        if self._loaded:
            raise BgeError('BGE_ALREADY_LOADED')
        resource_gate(available_ram(),serial=serial)
        verify_files()  # Pinned bytes must pass before torch or model imports.
        resource_gate(available_ram(),serial=serial)
        verify_graph_files()
        import numpy as np
        import onnxruntime as ort
        from .bge_tokenizer import PinnedTokenizer
        if ort.__version__ != RUNTIME_VERSION:
            raise BgeError('BGE_ORT_RUNTIME_CHANGED')
        ort.disable_telemetry_events()
        root = str(Path(root).resolve())
        self._tokenizer = PinnedTokenizer.from_pretrained(root, local_files_only=True, trust_remote_code=False, token=False)
        options = ort.SessionOptions()
        options.intra_op_num_threads = CONFIG['threads']; options.inter_op_num_threads = 1
        options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
        options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        options.log_severity_level = 3
        resource_gate(available_ram(), phase='PRE_WEIGHTS',serial=serial)
        self._session = ort.InferenceSession(str(GRAPH_ROOT / 'bge-fp32.onnx'), sess_options=options, providers=['CPUExecutionProvider'])
        self._session.disable_fallback()
        if self._session.get_providers() != ['CPUExecutionProvider'] or {item.name for item in self._session.get_inputs()} != {'input_ids', 'attention_mask'} or len(self._session.get_outputs()) != 1:
            raise BgeError('BGE_GRAPH_RUNTIME_IO_CHANGED')
        self._np = np
        self._loaded = True

    def warmup(self):
        if not self._loaded or self._ready:
            raise BgeError('BGE_WARMUP_STATE_INVALID')
        began = time.monotonic()
        values = self._score('stainless steel measuring cups', [
            'Robot vacuum replacement dust filter bags.',
            'Stainless steel measuring cups set with engraved measurement markings for baking.'], timeout=40)
        if values[1] <= values[0]:
            raise BgeError('BGE_WARMUP_ORDER_INVALID')
        # Proof queries and eligible candidate sets can end in a single pair.
        # Exercise dynamic batch=1 before any request is admitted.
        self._score('stainless steel measuring cups', [
            'Stainless steel measuring cups set with engraved measurement markings for baking.'], timeout=40)
        self.warmup_seconds = time.monotonic() - began
        self._ready = True

    def ready(self):
        return self._ready

    def score(self, query, documents, *, timeout):
        validate_input(query, documents, timeout)
        if not self._ready:
            raise BgeError('BGE_NOT_WARM')
        return self._score(query, documents, timeout=timeout)

    def _score(self, query, documents, *, timeout):
        validate_input(query, documents, timeout)
        deadline = time.monotonic() + min(40, timeout)
        if not self._lock.acquire(timeout=max(0, deadline - time.monotonic())):
            raise BgeError('BGE_LOCK_DEADLINE')
        try:
            scores = []
            for start in range(0, len(documents), CONFIG['batch_size']):
                if time.monotonic() >= deadline:
                    raise BgeError('BGE_SCORE_DEADLINE')
                pairs = [[query, document] for document in documents[start:start + CONFIG['batch_size']]]
                batch = self._tokenizer(pairs, padding=True, truncation=True,
                    max_length=CONFIG['max_length'], return_tensors='np')
                if set(batch) != {'input_ids', 'attention_mask'}:
                    raise BgeError('BGE_TOKENIZER_INPUT_CHANGED')
                output = self._session.run(None, dict(batch))[0]
                if output.dtype != self._np.float32 or output.size != len(pairs):
                    raise BgeError('BGE_GRAPH_OUTPUT_PRECISION_CHANGED')
                scores.extend(float(value) for value in output.reshape(-1))
                # CPU kernels cannot be interrupted; discard late results.
                if time.monotonic() >= deadline:
                    raise BgeError('BGE_SCORE_DEADLINE')
            if len(scores) != len(documents) or any(type(score) is not float or not math.isfinite(score) for score in scores):
                raise BgeError('BGE_SCORE_INVALID')
            return scores
        finally:
            self._lock.release()
