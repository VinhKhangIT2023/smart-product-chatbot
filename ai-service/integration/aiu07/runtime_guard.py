"""Controller audit policy; installed only by the approved runtime entry."""
import os
from pathlib import Path
import re
import socket
import sys

from aiu06.authorization import LEDGER
from aiu06.serial_product import ENTRY, SLOT
from aiu06.serial_runtime import phase_spawn_allowed


class ControllerAudit:
    def __init__(self, deployment, grant_root, model_root, *, maintenance=False):
        self.deployment = deployment
        self.maintenance = maintenance
        self.roots = tuple(p.resolve() for p in (grant_root, model_root, deployment.work_root/'serial'))
        if maintenance:
            self.roots += (deployment.snapshot_root.resolve(),deployment.artifact_root.resolve())
        context = deployment.context_path.resolve()
        self.context = context
        self.allowed_files = {Path(str(p)+s).resolve() for p in (context, LEDGER) for s in ('','-journal','-wal','-shm')}
        self.allowed_files.update((context.with_suffix('.fence'), context.with_suffix('.lock'),
                                   SLOT.resolve(), Path(str(SLOT)+'.blocked').resolve()))
        if maintenance:
            self.allowed_files={SLOT.resolve(),Path(str(SLOT)+'.blocked').resolve()}

    def __call__(self, event, values):
        if event in ('socket.connect','socket.bind'):
            frame = sys._getframe(1)
            fallback = getattr(socket,'_fallback_socketpair',None)
            listener = frame.f_locals.get('lsock')
            if fallback and frame.f_code is fallback.__code__:
                if event=='socket.bind' and values[0] is listener and values[1] in (('127.0.0.1',0),('::1',0)):
                    return
                if event=='socket.connect' and values[0] is frame.f_locals.get('csock') and listener is not None and values[1]==listener.getsockname()[:2]:
                    return
            address = values[1]
            if isinstance(address,tuple):
                if address[0] in ('localhost','127.0.0.1','::1') and address[1] == (self.deployment.ai_port if event=='socket.bind' else 3306):
                    return
                if not self.maintenance and event=='socket.connect' and address[1]==443:
                    return  # Fixed OpenRouter client also checks every HTTP/body/grant.
            raise PermissionError('AIU07_CONTROLLER_NETWORK_FORBIDDEN')
        if event=='socket.getaddrinfo' and values[0] not in (('localhost','127.0.0.1','::1') if self.maintenance else ('localhost','127.0.0.1','::1','openrouter.ai')):
            raise PermissionError('AIU07_CONTROLLER_DNS_FORBIDDEN')
        if event=='subprocess.Popen':
            executable,argv,cwd,_ = values
            if phase_spawn_allowed(executable,argv,cwd,ENTRY,self.deployment.work_root/'serial'):
                return
            raise PermissionError('AIU07_CONTROLLER_SUBPROCESS_FORBIDDEN')
        if event in ('os.system','os.spawn','os.exec'):
            raise PermissionError('AIU07_CONTROLLER_SUBPROCESS_FORBIDDEN')
        if event=='open' and not isinstance(values[0],int):
            path = Path(values[0]).resolve()
            if path.name=='.env':
                raise PermissionError('AIU07_CONTROLLER_DOTENV_FORBIDDEN')
            mode, flags = values[1:]
            writing = isinstance(mode,str) and any(c in mode for c in 'wax+') or bool(flags & (os.O_WRONLY|os.O_RDWR|os.O_CREAT|os.O_TRUNC|os.O_APPEND))
            witness_temp = not self.maintenance and path.parent==self.context.parent and re.fullmatch('context[.]fence[.][0-9a-f-]{36}',path.name)
            if writing and path not in self.allowed_files and not witness_temp and not any(path.is_relative_to(root) for root in self.roots):
                raise PermissionError('AIU07_CONTROLLER_WRITE_SCOPE')
