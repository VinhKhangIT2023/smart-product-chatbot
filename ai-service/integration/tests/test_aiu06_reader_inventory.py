"""Current receipt supersedes stale demo PIDs, never stale callback identity."""
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import aiu06.authorization as auth
from aiu04.guard import GuardError


class ReaderInventoryTests(unittest.TestCase):
    def setUp(self):
        spec=importlib.util.spec_from_file_location('paid_operator_fixture',Path(__file__).parents[2]/'scripts/aiu06_paid_operator.py')
        self.operator=importlib.util.module_from_spec(spec);spec.loader.exec_module(self.operator)
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup);self.root=Path(self.temp.name)
        self.ai=self.root/'ai-service';entry=self.ai/'System_ChatBox/scripts/run_catalog_service_local.py';entry.parent.mkdir(parents=True);entry.write_text('fixture entry')
        callback=self.root/'web-platform/scripts/callback_bridge.py';callback.parent.mkdir(parents=True);callback.write_text('fixture callback')
        stamp='2026-10-29T01:00:00Z'
        self.receipt=dict(entry=str(entry),pid=1,launcher_pid=2,started_at_utc=stamp,launcher_started_at_utc=stamp,chat_mode='STANDING_B',provider_enabled=True)
        self.inventory=[dict(pid=77,started_at_utc=stamp,scripts=[str(entry)]),dict(pid=3,started_at_utc=stamp,scripts=[str(callback)])]
        self.stamp=auth.iso_process_time(stamp)
        self.operator.AI=self.ai;self.operator.PRODUCT=self.root

    def test_current_demo_and_launcher_replace_old_inventory_pids(self):
        with patch.object(auth,'process_time',return_value=self.stamp) as native:
            rows=self.operator.retained_readers(self.receipt,self.inventory)
        self.assertEqual([row['pid'] for row in rows],[1,2,3]);self.assertEqual([call.args[0] for call in native.call_args_list],[1,2,3])

    def test_reused_callback_pid_and_missing_callback_remain_closed(self):
        with patch.object(auth,'process_time',side_effect=lambda pid:self.stamp+(pid==3)):
            with self.assertRaisesRegex(GuardError,'CALLER_INVENTORY_CHANGED'):self.operator.retained_readers(self.receipt,self.inventory)
        with self.assertRaisesRegex(GuardError,'CALLBACK_INVENTORY_REQUIRED'):self.operator.retained_readers(self.receipt,self.inventory[:1])

    def test_unexpected_demo_mode_is_not_accepted_as_compatible_reader(self):
        self.receipt['chat_mode']='OTHER'
        with self.assertRaisesRegex(GuardError,'LEGACY_RECEIPT_CONFIG_CHANGED'):self.operator.retained_readers(self.receipt,self.inventory)
