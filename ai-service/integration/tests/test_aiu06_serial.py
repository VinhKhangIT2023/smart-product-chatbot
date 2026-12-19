import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

from aiu06.serial_runtime import (SerialError, PhaseProcess, serial_turn,
                                  capacity_slot, strict_frame)
from aiu06.serial_window import SerialWindow, serial_sources, verify_child_activation

FIXTURE = Path(__file__).parent / 'fixtures/serial_phase.py'


class FixtureGrant:
    def __init__(self, payload):
        self.payload = payload
        self.calls = []
    def claim(self, case):
        self.calls.append(case)
        return self.payload


class SerialTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.children = []

    def factory(self, *args):
        value = PhaseProcess(*args)
        self.children.append(value)
        return value

    def turn(self, *, startup=None, grant=None, seconds=10, factory=None):
        return serial_turn(FIXTURE, self.root / 'run', time.monotonic()+seconds, startup or {},
            slot=self.root / 'capacity.lock', authorize_bge=grant, phase_factory=factory or self.factory)

    def test_reap_minilm_before_bge_then_tie_order_and_no_restart(self):
        grant = FixtureGrant(dict(previous=str(self.root / 'run/minilm/exited.json')))
        with self.turn(grant=grant) as turn:
            self.assertEqual(turn.retrieval('resolve', dict(text='mug')), ['mug'])
            ids = turn.retrieval('rrf', {})
            self.assertEqual(turn.score('mug', ids, ['one', 'two', 'three']), ['a', 'c', 'b'])
            with self.assertRaisesRegex(SerialError, 'PHASE_ORDER'):
                turn.retrieval('resolve', dict(text='other'))
            self.assertEqual([(e['event'], e['phase']) for e in turn.events],
                [('STARTED', 'minilm'), ('REAPED', 'minilm'), ('STARTED', 'bge'), ('REAPED', 'bge')])
        self.assertEqual(len(grant.calls), 1)
        self.assertEqual(len(self.children), 2)
        self.assertTrue(all(child.closed and child.process.returncode == 0 for child in self.children))

    def test_no_grant_stops_minilm_and_never_starts_bge(self):
        with self.turn() as turn:
            turn.retrieval('probe', {})
            with self.assertRaisesRegex(SerialError, 'BGE_WINDOW_REQUIRED'):
                turn.score('mug', ['a'], ['one'])
            self.assertIsNone(turn.child)
        self.assertFalse((self.root / 'run/bge').exists())

    def test_capacity_is_exclusive_and_released(self):
        slot = self.root / 'capacity.lock'
        with capacity_slot(slot):
            with self.assertRaisesRegex(SerialError, 'CAPACITY_BUSY'):
                with capacity_slot(slot):
                    self.fail('second slot')
        with capacity_slot(slot):
            pass

    def test_independent_controller_process_cannot_take_the_slot(self):
        slot = self.root / 'capacity.lock'
        code = """import sys
from pathlib import Path
sys.path.insert(0, sys.argv[1])
from aiu06.serial_runtime import capacity_slot, SerialError
try:
    with capacity_slot(Path(sys.argv[2])): print('ACQUIRED')
except SerialError as exc: print(str(exc))
"""
        def probe():
            value = subprocess.run([sys._base_executable, '-I', '-S', '-B', '-c', code,
                str(Path(__file__).parents[1]), str(slot)], capture_output=True, timeout=5,
                creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
            self.assertEqual(value.returncode, 0)
            return value.stdout.strip()
        with capacity_slot(slot):
            self.assertEqual(probe(), b'SERIAL_CAPACITY_BUSY')
        self.assertEqual(probe(), b'ACQUIRED')

    def test_actual_bge_entry_rejects_unscoped_grant_before_model_import(self):
        entry = Path(__file__).parents[2] / 'scripts/aiu06_serial_phase.py'
        with self.assertRaises(SerialError):
            PhaseProcess(entry, 'bge', self.root / 'bge', time.monotonic()+5,
                dict(serial_grant_path=str(self.root / 'not-approved.json'), serial_case_sha256='a'*64))
        self.assertFalse((self.root / 'worker-claimed.json').exists())

    def test_startup_crash_malformed_nonce_and_timeout_never_advance(self):
        for index, behavior in enumerate(('crash', 'bad_json', 'wrong_nonce', 'hang')):
            with self.subTest(behavior=behavior):
                run = self.root / str(index)
                began = time.monotonic()
                with self.assertRaises(SerialError):
                    PhaseProcess(FIXTURE, 'minilm', run, time.monotonic()+.5, dict(behavior=behavior))
                self.assertLess(time.monotonic()-began, 4)

    def test_blocked_stdin_write_is_bounded_and_reaped(self):
        child = PhaseProcess(FIXTURE, 'minilm', self.root / 'blocked', time.monotonic()+1.0, dict(behavior='no_read'))
        began = time.monotonic()
        try:
            with self.assertRaisesRegex(SerialError, 'DEADLINE'):
                child.call('rrf', dict(text='x'*1000000))
        finally:
            child.close()
        self.assertLess(time.monotonic()-began, 3)
        self.assertTrue(child.closed)
        self.assertIsNotNone(child.process.returncode)

    def test_nonfinite_wrong_count_and_invalid_input_do_not_retry(self):
        for index, behavior in enumerate(('score_nan', 'wrong_count')):
            with self.subTest(behavior=behavior):
                grant = FixtureGrant(dict(behavior=behavior))
                with serial_turn(FIXTURE, self.root / str(index), time.monotonic()+10, {},
                        slot=self.root / 'capacity.lock', authorize_bge=grant, phase_factory=self.factory) as turn:
                    with self.assertRaises(SerialError):
                        turn.score('mug', ['a', 'b', 'c'], ['one', 'two', 'three'])
                    self.assertIsNone(turn.child)
                self.assertEqual(len(grant.calls), 1)
        with self.turn(grant=FixtureGrant({})) as turn:
            for ids, docs in ((['a', 'a'], ['one', 'two']), (['a'], [])):
                with self.assertRaisesRegex(SerialError, 'SCORE_INPUT'):
                    turn.score('mug', ids, docs)

    def test_uncertain_cleanup_blocks_subsequent_processes(self):
        class Unreapable:
            pid = 123
            phase = 'minilm'
            def call(self, *args): return []
            def close(self): raise SerialError('SERIAL_CHILD_NOT_REAPED')
        slot = self.root / 'capacity.lock'
        with self.assertRaisesRegex(SerialError, 'NOT_REAPED'):
            with self.turn(factory=lambda *args: Unreapable()) as turn:
                turn.retrieval('probe', {})
        self.assertTrue(Path(str(slot)+'.blocked').exists())
        with self.assertRaisesRegex(SerialError, 'INSPECTION_REQUIRED'):
            with capacity_slot(slot):
                self.fail('must stay blocked')

    def test_strict_frame_rejects_duplicate_nonfinite_overflow_and_invalid_utf8(self):
        for raw in (b'{"a":1,"a":2}', b'{"a":NaN}', b'{"a":1e9999}', b'\xff'):
            with self.subTest(raw=raw), self.assertRaises(SerialError):
                strict_frame(raw)


class WindowTests(unittest.TestCase):
    def setUp(self):
        from datetime import datetime, timedelta, timezone
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.path = self.root / 'grant.json'
        self.case = 'a'*64
        self.grant = dict(approved=True, scope='AIU06_SERIAL_FREE_REHEARSAL', paid=False, demo_restart=False,
            max_cold_starts=1, max_score_requests=1, case_sha256=self.case, source=serial_sources(),
            expires_at_utc=(datetime.now(timezone.utc)+timedelta(minutes=5)).isoformat())
        self.path.write_text(json.dumps(self.grant))

    def test_exact_grant_and_child_are_each_single_use(self):
        window = SerialWindow(self.path)
        payload = window.claim(self.case)
        with self.assertRaisesRegex(SerialError, 'ALREADY_USED'):
            window.claim(self.case)
        verify_child_activation(payload['serial_grant_path'], payload['serial_case_sha256'])
        with self.assertRaises(FileExistsError):
            verify_child_activation(payload['serial_grant_path'], payload['serial_case_sha256'])

    def test_scope_case_source_or_activation_drift_rejects(self):
        for key, value in (('approved', False), ('scope', 'R15-A'), ('paid', True), ('demo_restart', True),
                           ('max_cold_starts', 2), ('case_sha256', 'b'*64), ('source', {})):
            grant = dict(self.grant, **{key: value})
            self.path.write_text(json.dumps(grant))
            with self.subTest(key=key), self.assertRaises(SerialError):
                SerialWindow(self.path).claim(self.case)
            self.assertFalse((self.root / 'activation.json').exists())


if __name__ == '__main__':
    unittest.main()
