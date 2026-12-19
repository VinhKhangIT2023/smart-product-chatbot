import sys
import unittest
from unittest.mock import patch
from aiu06.bge import BgeError, CONFIG, LocalBge, MIN_AVAILABLE_RAM, resource_gate, validate_input


class BgeTrialTests(unittest.TestCase):
    def test_resource_boundary_refuses_bool_and_insufficient_memory(self):
        for free in (True, None, MIN_AVAILABLE_RAM - 1):
            with self.subTest(free=free), self.assertRaisesRegex(BgeError, 'AVAILABLE_RAM'):
                resource_gate(free)
        resource_gate(MIN_AVAILABLE_RAM)

    def test_load_is_blocked_before_file_verifier_and_torch_import(self):
        calls = []
        before = 'torch' in sys.modules
        with patch('aiu06.bge.available_ram', return_value=MIN_AVAILABLE_RAM - 1):
            with self.assertRaisesRegex(BgeError, 'AVAILABLE_RAM'):
                LocalBge().load('unused', lambda: calls.append('verify'))
        self.assertEqual(calls, [])
        self.assertEqual('torch' in sys.modules, before)

    def test_bytes_verification_failure_precedes_model_import(self):
        before = 'torch' in sys.modules
        def invalid(): raise ValueError('PIN_MISMATCH')
        with patch('aiu06.bge.available_ram', return_value=MIN_AVAILABLE_RAM):
            with self.assertRaisesRegex(ValueError, 'PIN_MISMATCH'):
                LocalBge().load('unused', invalid)
        self.assertEqual('torch' in sys.modules, before)

    def test_score_never_autoloads_model(self):
        worker = LocalBge()
        self.assertFalse(worker.ready())
        with self.assertRaisesRegex(BgeError, 'BGE_NOT_WARM'):
            worker.score('query', ['document'], timeout=1)

    def test_query_document_batch_and_timeout_bounds(self):
        for query, docs, timeout in [('', ['d'], 1), ('q' * 2001, ['d'], 1), ('q', [], 1),
                ('q', ['d'] * 17, 1), ('q', ['d'] * 65, 1), ('q', ['d' * 6001], 1), ('q', [None], 1),
                ('q', ['d'], True), ('q', ['d'], float('inf')), ('q', ['d'], float('nan')), ('q', ['d'], 0)]:
            with self.subTest(query=query[:5], count=len(docs), timeout=timeout), self.assertRaises(BgeError):
                validate_input(query, docs, timeout)
        validate_input('q' * 2000, ['d' * 6000] * 16, 40)

    def test_approved_cpu_configuration_is_explicit(self):
        self.assertEqual(CONFIG, dict(device='cpu', dtype='float32', batch_size=2, max_length=384, threads=6))


if __name__ == '__main__': unittest.main()
