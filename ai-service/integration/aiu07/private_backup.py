"""User-scoped Windows DPAPI for backup bytes, no plaintext files or key export."""
import ctypes
from ctypes import wintypes
import os


class Blob(ctypes.Structure):
    _fields_=[('size',wintypes.DWORD),('data',ctypes.POINTER(ctypes.c_ubyte))]


def crypt(data, *, decrypt=False):
    limit=512*1024**2+(1024**2 if decrypt else 0)
    if os.name!='nt' or type(data) is not bytes or not 0<len(data)<=limit:
        raise ValueError('CLONE_PRIVATE_BACKUP_INPUT_INVALID')
    buffer=ctypes.create_string_buffer(data,len(data))
    source=Blob(len(data),ctypes.cast(buffer,ctypes.POINTER(ctypes.c_ubyte)))
    result=Blob()
    api=ctypes.WinDLL('crypt32',use_last_error=True)
    function=api.CryptUnprotectData if decrypt else api.CryptProtectData
    function.argtypes=[ctypes.POINTER(Blob),ctypes.c_void_p,ctypes.POINTER(Blob),ctypes.c_void_p,
                       ctypes.c_void_p,wintypes.DWORD,ctypes.POINTER(Blob)]
    function.restype=wintypes.BOOL
    if not function(ctypes.byref(source),None,None,None,None,1,ctypes.byref(result)):
        raise OSError('CLONE_DPAPI_OPERATION_FAILED')
    free=ctypes.WinDLL('kernel32').LocalFree
    free.argtypes=[ctypes.c_void_p];free.restype=ctypes.c_void_p
    try:return ctypes.string_at(result.data,result.size)
    finally:free(ctypes.cast(result.data,ctypes.c_void_p))
