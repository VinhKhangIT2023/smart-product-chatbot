"""Read-only resource measurements and one non-renewable copy deadline."""
import ctypes
from ctypes import wintypes
import os
from pathlib import Path
import shutil
import time
import threading

from .session_policy import require

WINDOW_SECONDS=7200
PYTHON_COMMIT=512*1024**2
VENDOR_COMMIT=256*1024**2
HOST_FLOOR=1024**3
BACKUP_LIMIT=25*1024**3
CLONE_LIMIT=20*1024**3


def profile():
    return dict(window_seconds=WINDOW_SECONDS,python_commit_bytes=PYTHON_COMMIT,vendor_commit_bytes=VENDOR_COMMIT,
                host_floor_bytes=HOST_FLOOR,backup_bytes=BACKUP_LIMIT,clone_growth_bytes=CLONE_LIMIT,
                restore_binlog='SESSION_OFF_CLONE_RESTORE_ONLY')


def memory(handle=None):
    class Counters(ctypes.Structure):
        _fields_=[('cb',wintypes.DWORD),('faults',wintypes.DWORD)]+[(n,ctypes.c_size_t) for n in
            ('peak_rss','rss','peak_paged','paged','peak_nonpaged','nonpaged','pagefile','peak_commit','private')]
    kernel=ctypes.WinDLL('kernel32',use_last_error=True)
    kernel.GetCurrentProcess.restype=wintypes.HANDLE
    handle=kernel.GetCurrentProcess() if handle is None else handle
    api=ctypes.WinDLL('psapi',use_last_error=True).GetProcessMemoryInfo
    api.argtypes=[wintypes.HANDLE,ctypes.POINTER(Counters),wintypes.DWORD];api.restype=wintypes.BOOL
    c=Counters();c.cb=ctypes.sizeof(c)
    require(api(handle,ctypes.byref(c),c.cb),'COPY_MEMORY_QUERY_FAILED')
    return dict(commit_bytes=c.private,peak_commit_bytes=c.peak_commit,rss_bytes=c.rss)


def available():
    class State(ctypes.Structure):
        _fields_=[('size',wintypes.DWORD),('load',wintypes.DWORD)]+[(n,ctypes.c_ulonglong) for n in
            ('total','free','page_total','page_free','virtual_total','virtual_free','extended')]
    state=State();state.size=ctypes.sizeof(state)
    api=ctypes.WinDLL('kernel32',use_last_error=True).GlobalMemoryStatusEx
    api.argtypes=[ctypes.POINTER(State)];api.restype=wintypes.BOOL
    require(api(ctypes.byref(state)),'COPY_HOST_MEMORY_QUERY_FAILED')
    return state.free


class CopyResources:
    def __init__(self,*,stop_file=None):
        self.lock=threading.RLock()
        self.stop_file=Path(stop_file) if stop_file is not None else None
        self.started=time.monotonic();self.deadline=self.started+WINDOW_SECONDS
        self.disk_c=shutil.disk_usage('C:/').free;self.disk_d=shutil.disk_usage('D:/').free
        self.last={};self.peaks=dict(python_commit_bytes=0,vendor_commit_bytes=0,c_growth_bytes=0,d_growth_bytes=0)
        self.minimum_host_free=None
        self.guard()

    def guard(self,process=None):
        with self.lock:self._guard(process)

    def _guard(self,process=None):
        require(self.stop_file is None or not self.stop_file.exists(),'COPY_OPERATOR_STOP')
        require(time.monotonic()<self.deadline,'COPY_WINDOW_EXPIRED')
        own=memory();free=available()
        c=max(0,self.disk_c-shutil.disk_usage('C:/').free);d=max(0,self.disk_d-shutil.disk_usage('D:/').free)
        self.minimum_host_free=free if self.minimum_host_free is None else min(free,self.minimum_host_free)
        self.peaks['python_commit_bytes']=max(self.peaks['python_commit_bytes'],own['peak_commit_bytes'])
        self.peaks['c_growth_bytes']=max(self.peaks['c_growth_bytes'],c)
        self.peaks['d_growth_bytes']=max(self.peaks['d_growth_bytes'],d)
        self.last=dict(elapsed_seconds=time.monotonic()-self.started,host_free_bytes=free,**self.peaks)
        require(own['peak_commit_bytes']<=PYTHON_COMMIT,'COPY_PYTHON_COMMIT_CAP')
        require(free>=HOST_FLOOR,'COPY_HOST_RAM_FLOOR')
        require(c<=CLONE_LIMIT and d<=BACKUP_LIMIT,'COPY_DRIVE_GROWTH_CAP')
        if process is not None and process.poll() is None:
            # Query the handle returned for this child, never a PID found by name.
            m=memory(int(process._handle))
            self.peaks['vendor_commit_bytes']=max(self.peaks['vendor_commit_bytes'],m['peak_commit_bytes'])
            require(m['peak_commit_bytes']<=VENDOR_COMMIT,'COPY_VENDOR_COMMIT_CAP')

    def snapshot(self):
        return dict(self.last,peaks=dict(self.peaks),minimum_host_free_bytes=self.minimum_host_free,
                    window_seconds=WINDOW_SECONDS,limits='Sampled resource measurements; no model or provider.')
