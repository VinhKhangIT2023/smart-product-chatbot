"""Read-only Windows process identities for exclusive maintenance/copy preflight."""
import ctypes
from ctypes import wintypes
import os
from .session_policy import require


def processes():
    class Entry(ctypes.Structure):
        _fields_=[('size',wintypes.DWORD),('usage',wintypes.DWORD),('pid',wintypes.DWORD),('heap',ctypes.c_size_t),
            ('module',wintypes.DWORD),('threads',wintypes.DWORD),('parent',wintypes.DWORD),('priority',wintypes.LONG),
            ('flags',wintypes.DWORD),('exe',wintypes.WCHAR*260)]
    kernel=ctypes.WinDLL('kernel32',use_last_error=True)
    kernel.CreateToolhelp32Snapshot.argtypes=(wintypes.DWORD,wintypes.DWORD);kernel.CreateToolhelp32Snapshot.restype=wintypes.HANDLE
    for name in ('Process32FirstW','Process32NextW'):
        f=getattr(kernel,name);f.argtypes=(wintypes.HANDLE,ctypes.POINTER(Entry));f.restype=wintypes.BOOL
    kernel.CloseHandle.argtypes=(wintypes.HANDLE,)
    h=kernel.CreateToolhelp32Snapshot(2,0)
    require(h not in (None,ctypes.c_void_p(-1).value),'AIU07_NATIVE_INVENTORY_FAILED')
    try:
        row=Entry();row.size=ctypes.sizeof(Entry)
        require(kernel.Process32FirstW(h,ctypes.byref(row)),'AIU07_NATIVE_INVENTORY_FAILED')
        output={}
        while True:
            output[int(row.pid)]=dict(parent=int(row.parent),exe=row.exe.casefold())
            if not kernel.Process32NextW(h,ctypes.byref(row)):
                require(ctypes.get_last_error()==18,'AIU07_NATIVE_INVENTORY_FAILED');return output
    finally:kernel.CloseHandle(h)


def require_quiet():
    rows=processes();allowed={os.getpid()}
    if os.getppid() in rows and rows[os.getppid()]['exe'].startswith('python'):allowed.add(os.getppid())
    busy={pid for pid,r in rows.items() if r['exe'] in ('java.exe','ngrok.exe') or
          r['exe'].startswith('python') and r['exe'].endswith('.exe')}
    require(busy<=allowed,'AIU07_OTHER_RUNTIME_REQUIRES_DRAIN')
