"""Pure audit policy checks. The process-wide audit hook is not installed."""
from pathlib import Path
import os
import unittest

from aiu07.runtime_guard import ControllerAudit
from aiu07.deployment import Deployment


class AuditTests(unittest.TestCase):
    def setUp(self):
        self.target=Deployment.REHEARSAL
        self.guard=ControllerAudit(self.target,self.target.work_root/'fixture-grant',self.target.work_root/'fixture-model')

    def test_network_is_loopback_service_sql_or_guarded_https_only(self):
        self.guard('socket.bind',(None,('127.0.0.1',8001)))
        self.guard('socket.connect',(None,('127.0.0.1',3306)))
        self.guard('socket.getaddrinfo',('openrouter.ai',443))
        for event,values in (('socket.bind',(None,('0.0.0.0',8001))),
                             ('socket.bind',(None,('127.0.0.1',8000))),
                             ('socket.connect',(None,('example.com',80))),
                             ('socket.getaddrinfo',('unapproved.example',443))):
            with self.subTest(event=event),self.assertRaises(PermissionError):
                self.guard(event,values)

    def test_published_artifacts_and_dotenv_cannot_be_written_or_read(self):
        self.guard('open',(str(self.target.context_path),'w',os.O_WRONLY))
        self.guard('open',(str(self.target.work_root/'serial/fixture/status.json'),'w',os.O_WRONLY))
        with self.assertRaisesRegex(PermissionError,'WRITE_SCOPE'):
            self.guard('open',(str(self.target.artifact_root/'proof.json'),'w',os.O_WRONLY))
        with self.assertRaisesRegex(PermissionError,'DOTENV'):
            self.guard('open',(str(self.target.work_root/'.env'),'r',0))
        with self.assertRaisesRegex(PermissionError,'SUBPROCESS'):
            self.guard('os.system',('unapproved',))


if __name__=='__main__':unittest.main()
