"""Bounded native pipes, owned-handle cancellation and sanitized diagnostics."""
from contextlib import contextmanager
import hashlib
import os
import queue
import re
import subprocess
import threading
import time

from .session_policy import require

BLOCK=64*1024
STDERR_LIMIT=64*1024


class VendorFailure(RuntimeError):
    def __init__(self,details):
        super().__init__('CLONE_VENDOR_STREAM_FAILED');self.details=details


class Vendor:
    def __init__(self,argv,*,env,resources,input_blocks=None):
        self.resources=resources;self.reason=None;self.error=None
        self.output=queue.Queue(maxsize=2);self.stopped=threading.Event()
        self.stdout_bytes=self.stdin_bytes=0;self.stderr_bytes=0;self.stderr_hash=hashlib.sha256();self.stderr_prefix=bytearray()
        self.process=subprocess.Popen(argv,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,
            env=env,creationflags=subprocess.CREATE_NO_WINDOW if os.name=='nt' else 0)
        def fail(code):
            if self.reason is None:self.reason=code
            if self.process.poll() is None:self.process.kill()
        def deliver(value):
            while not self.stopped.is_set():
                try:self.output.put(value,timeout=.1);return
                except queue.Full:continue
        def output():
            try:
                while not self.stopped.is_set():
                    raw=self.process.stdout.read(BLOCK)
                    if not raw:break
                    self.stdout_bytes+=len(raw);deliver(raw)
            except Exception:fail('STDOUT_READ_FAILED')
            finally:deliver(None)
        def stderr():
            try:
                while True:
                    raw=self.process.stderr.read(BLOCK)
                    if not raw:return
                    self.stderr_bytes+=len(raw);self.stderr_hash.update(raw)
                    if len(self.stderr_prefix)<STDERR_LIMIT:
                        self.stderr_prefix.extend(raw[:STDERR_LIMIT-len(self.stderr_prefix)])
            except Exception:fail('STDERR_READ_FAILED')
        def writer():
            try:
                if input_blocks is not None:
                    for raw in input_blocks:
                        require(type(raw) is bytes and len(raw)<=16*1024**2+4096,'COPY_STDIN_BLOCK_BOUND')
                        resources.guard(self.process)
                        require(self.process.stdin.write(raw)==len(raw),'STDIN_PARTIAL_WRITE')
                        self.stdin_bytes+=len(raw)
                    self.process.stdin.flush()
            except Exception as exc:
                fail(str(exc) if re.fullmatch('[A-Z0-9_]{1,80}',str(exc)) else 'STDIN_WRITE_FAILED')
            finally:
                try:self.process.stdin.close()
                except OSError:fail('STDIN_CLOSE_FAILED')
        def watch():
            while not self.stopped.wait(.25):
                try:resources.guard(self.process)
                except Exception as exc:
                    fail(str(exc) if re.fullmatch('[A-Z0-9_]{1,80}',str(exc)) else 'RESOURCE_QUERY_FAILED');return
        self.threads=[threading.Thread(target=f,name='copy-'+f.__name__) for f in (output,stderr,writer,watch)]
        for thread in self.threads:thread.start()

    def blocks(self):
        while True:
            try:raw=self.output.get(timeout=.25)
            except queue.Empty:
                self.resources.guard(self.process);continue
            if raw is None:break
            self.resources.guard(self.process);yield raw

    def close(self,*,cancel=False):
        if cancel and self.process.poll() is None:self.process.kill()
        try:
            # Even silent native operations remain under the shared deadline.
            while self.process.poll() is None:
                self.resources.guard(self.process)
                try:self.process.wait(timeout=.5)
                except subprocess.TimeoutExpired:continue
        except BaseException:
            if self.process.poll() is None:self.process.kill()
            self.process.wait(timeout=10)
            raise
        finally:
            self.stopped.set()
            for thread in self.threads:thread.join(timeout=10)
            for pipe in (self.process.stdout,self.process.stderr):pipe.close()
        require(not any(t.is_alive() for t in self.threads),'COPY_NATIVE_THREADS_NOT_REAPED')
        details=dict(exit_code=self.process.returncode,reason=self.reason,stdout_bytes=self.stdout_bytes,
                     stdin_bytes=self.stdin_bytes,stderr_bytes=self.stderr_bytes,stderr_sha256=self.stderr_hash.hexdigest())
        match=re.search(rb'ERROR\s+(\d{3,5})',self.stderr_prefix)
        if match:details['mysql_error_number']=int(match[1])
        if not cancel and (self.reason is not None or self.process.returncode!=0):raise VendorFailure(details)
        return details


@contextmanager
def native_stream(argv,*,env,resources,input_blocks=None):
    worker=Vendor(argv,env=env,resources=resources,input_blocks=input_blocks)
    try:
        yield worker
    except BaseException:
        worker.close(cancel=True)
        raise
    else:worker.close()
