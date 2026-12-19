"""Synthetic aggregate monitor witnesses; no native sampler or app starts."""
from datetime import datetime,timedelta,timezone
from pathlib import Path
import json
import tempfile
import unittest
from unittest.mock import patch
from aiu04.guard import GuardError
from aiu07 import task_memory as memory


class TaskMemoryTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.root=Path(self.temp.name);self.path=self.root/'tmp/aiu07/private/memory/fixture/policy.json'
        self.path.parent.mkdir(parents=True)
        self.policy=dict(approved=True,schema='aiu07-task-memory-v1',total_limit_bytes=6000000000,
                         stop_at_bytes=5200000000,host_floor_bytes=1073741824,
                         stop_available_bytes=1342177280,sample_ms=250,window_seconds=1800)
        self.path.write_text(json.dumps(self.policy))
        self.approval=dict(memory_policy_path=str(self.path),memory_policy_sha256=memory.auth.sha(self.path))
        now=datetime.now(timezone.utc)
        self.value=dict(policy_sha256=self.approval['memory_policy_sha256'],state='MONITORING',pid=123,
                        started_at_utc='fixture',utc=now.isoformat(),expires_at=(now+timedelta(seconds=1800)).isoformat(),
                        private_commit_bytes=4500000000,available_bytes=2000000000)
        for name,value in (('AI',self.root),('process_time',lambda _:1234),('iso_process_time',lambda _:1234)):
            p=patch.object(memory.auth,name,value);p.start();self.addCleanup(p.stop)
        self.save()

    def save(self):self.path.with_name('memory-current.json').write_text(json.dumps(self.value))
    def test_fresh_owned_below_threshold(self):memory.check(self.approval)

    def test_pressure_or_floor_closes_admission_before_total_ceiling(self):
        for field,value in (('private_commit_bytes',5200000000),('available_bytes',1342177280),('state','PRESSURE_STOP')):
            original=self.value[field];self.value[field]=value;self.save()
            with self.subTest(field=field),self.assertRaises(GuardError):memory.check(self.approval)
            self.value[field]=original

    def test_stale_future_or_expired_sample_is_rejected(self):
        now=datetime.now(timezone.utc)
        for field,value in (('utc',now-timedelta(seconds=3)),('utc',now+timedelta(seconds=5)),
                            ('expires_at',now-timedelta(seconds=1))):
            original=self.value[field];self.value[field]=value.isoformat();self.save()
            with self.subTest(field=field),self.assertRaises(GuardError):memory.check(self.approval)
            self.value[field]=original

    def test_policy_or_monitor_pid_cannot_change(self):
        with patch.object(memory.auth,'process_time',return_value=9999),self.assertRaises(GuardError):memory.check(self.approval)
        self.path.write_text(json.dumps(dict(self.policy,total_limit_bytes=7000000000)))
        with self.assertRaises(GuardError):memory.check(self.approval)
