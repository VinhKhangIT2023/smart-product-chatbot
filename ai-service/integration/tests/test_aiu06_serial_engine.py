"""Durable outcome checks for the serial lifecycle seam, without model loads."""
from contextlib import contextmanager,closing
from pathlib import Path
import sqlite3
import time
import unittest
from aiu04.context import ContextStore,ContextError
from aiu06.serial_runtime import SerialError
import test_aiu04_engine as engine_fixture


class SerialEngineTests(unittest.TestCase):
    def setUp(self):
        self.fixture=engine_fixture.EngineTests('test_end_skips_all_provider_calls')
        self.fixture.setUp();self.addCleanup(self.fixture.doCleanups)
        self.engine=self.fixture.engine
        self.engine.turn_seconds=420
        self.events=[]

    def resources(self,*,fail_enter=False,fail_exit=False):
        @contextmanager
        def own(sid,tid,deadline):
            self.events.append('enter')
            self.assertGreater(deadline-time.monotonic(),415)
            # The durable claim must already exist before capacity/model work.
            with closing(sqlite3.connect(self.fixture.store.path)) as db:
                self.assertEqual(db.execute('SELECT state FROM turns WHERE tid=?',(tid,)).fetchone()[0],'CLAIMED')
            if fail_enter:raise SerialError('SERIAL_CAPACITY_BUSY')
            try:yield
            finally:
                self.events.append('exit')
                if fail_exit:raise SerialError('SERIAL_CHILD_NOT_REAPED')
        self.engine.turn_resources=own

    def test_resources_close_before_commit_and_duplicate_never_reacquires(self):
        self.resources()
        finish=self.fixture.store.finish
        def checked(*a,**kw):
            self.assertEqual(self.events,['enter','exit'])
            return finish(*a,**kw)
        self.fixture.store.finish=checked
        result=self.fixture.run_turn('cảm ơn',[])
        self.assertEqual(result['outcome'],'SUCCESS')
        with self.assertRaises(ContextError):self.engine.execute(self.fixture.sid,'1','cảm ơn',['FIXED_VND'])
        self.assertEqual(self.events,['enter','exit'])

    def test_failed_capacity_does_not_dispatch_or_call_unentered_exit(self):
        self.resources(fail_enter=True)
        result=self.fixture.run_turn('cần mug',[])
        self.assertEqual((result['outcome'],result['error_code']),('REJECTED','SERIAL_CAPACITY_BUSY'))
        self.assertEqual(self.events,['enter']);self.assertFalse(self.fixture.client.calls)

    def test_uncertain_cleanup_never_commits_success_and_blocks_replay(self):
        self.resources(fail_exit=True)
        result=self.fixture.run_turn('cảm ơn',[])
        self.assertEqual((result['outcome'],result['error_code']),('UNKNOWN','SERIAL_CHILD_NOT_REAPED'))
        self.assertEqual(self.fixture.store.load(self.fixture.sid,self.fixture.binding)[1],0)
        with self.assertRaises(ContextError):self.engine.execute(self.fixture.sid,'1','cảm ơn',['FIXED_VND'])
        self.assertEqual(self.events,['enter','exit'])

    def test_cleanup_runs_on_provider_failure_and_no_replay(self):
        self.resources()
        result=self.fixture.run_turn('cần mug',[TimeoutError()])
        self.assertEqual(result['outcome'],'UNKNOWN')
        self.assertEqual(self.events,['enter','exit'])
        with self.assertRaises(ContextError):self.engine.execute(self.fixture.sid,'1','cần mug',['FIXED_VND'])
        self.assertEqual(len(self.fixture.client.calls),1)

    def test_480_second_lease_persists_without_changing_default(self):
        path=Path(self.fixture.temp.name)/'serial.sqlite'
        store=ContextStore(path,create=True,clock=lambda:1000,turn_lease_seconds=480)
        sid=store.create_session(self.fixture.binding,{'fixture':True})
        store.claim(sid,self.fixture.binding,'lease','a'*64)
        with closing(sqlite3.connect(path)) as db:self.assertEqual(db.execute('SELECT lease FROM turns').fetchone()[0],1480)
        self.assertEqual(self.fixture.store.turn_lease_seconds,120)

    def test_long_lease_still_expires_and_blocks_late_commit(self):
        path=Path(self.fixture.temp.name)/'lease-expiry.sqlite';now=[1000]
        store=ContextStore(path,create=True,clock=lambda:now[0],turn_lease_seconds=480)
        sid=store.create_session(self.fixture.binding,{'fixture':True})
        store.claim(sid,self.fixture.binding,'late','b'*64)
        now[0]=1480
        with self.assertRaises(ContextError):
            store.finish(sid,self.fixture.binding,'late',0,outcome='COMMITTED',state={'fixture':True},result_hash='a'*64)

    def test_uncertain_startup_cleanup_is_unknown_before_any_provider_call(self):
        @contextmanager
        def owned(*args):
            error=SerialError('SERIAL_CLEANUP_UNCERTAIN');error.owned_pid=123
            raise error
            yield
        self.engine.turn_resources=owned
        result=self.fixture.run_turn('cảm ơn',[])
        self.assertEqual(result['outcome'],'UNKNOWN');self.assertFalse(self.fixture.client.calls)
