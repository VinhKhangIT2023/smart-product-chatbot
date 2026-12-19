"""ORT integration seam with synthetic runtime objects, never model weights."""
import hashlib
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock,patch
import numpy as np
import aiu06.bge as bge


class OrtTests(unittest.TestCase):
    def setUp(self):
        self.session=SimpleNamespace(disable_fallback=Mock(),get_providers=lambda:['CPUExecutionProvider'],
            get_inputs=lambda:[SimpleNamespace(name=n) for n in ('input_ids','attention_mask')],get_outputs=lambda:[SimpleNamespace(name='logits')])
        self.session.run=Mock(side_effect=lambda _,batch:[np.arange(batch['input_ids'].shape[0],dtype=np.float32).reshape(-1,1)])
        self.tokenizer=Mock(side_effect=lambda pairs,**options:{name:np.ones((len(pairs),3),dtype=np.int64) for name in ('input_ids','attention_mask')})
        self.factory=Mock(return_value=self.session)
        self.ort=SimpleNamespace(__version__='1.31.0',disable_telemetry_events=Mock(),SessionOptions=SimpleNamespace,
            ExecutionMode=SimpleNamespace(ORT_SEQUENTIAL='fixture-sequential'),GraphOptimizationLevel=SimpleNamespace(ORT_ENABLE_ALL='fixture-all'),InferenceSession=self.factory)
        self.transformers=SimpleNamespace(AutoTokenizer=SimpleNamespace(from_pretrained=Mock(return_value=self.tokenizer)))

    def load(self):
        self.events=[]
        with (patch.dict(sys.modules,onnxruntime=self.ort),
                patch('aiu06.bge_tokenizer.PinnedTokenizer',self.transformers.AutoTokenizer),
                patch.object(bge,'verify_graph_files',side_effect=lambda:self.events.append('graph-hashes')),
                patch.object(bge,'available_ram',side_effect=[bge.MIN_AVAILABLE_RAM,bge.MIN_AVAILABLE_RAM,bge.PRE_WEIGHTS_RAM])):
            local=bge.LocalBge();local.load('fixture-tokenizer',lambda:self.events.append('model-hashes'))
        return local

    def test_cpu_only_session_and_fp32_warmup_are_required(self):
        local=self.load();self.assertEqual(self.events,['model-hashes','graph-hashes'])
        self.assertEqual(self.factory.call_args.kwargs['providers'],['CPUExecutionProvider']);self.session.disable_fallback.assert_called_once()
        options=self.factory.call_args.kwargs['sess_options'];self.assertEqual((options.intra_op_num_threads,options.inter_op_num_threads),(6,1))
        local.warmup();self.assertTrue(local.ready())
        call=self.tokenizer.call_args;self.assertEqual(call.kwargs,dict(padding=True,truncation=True,max_length=384,return_tensors='np'))

    def test_runtime_version_and_provider_drift_fail_before_readiness(self):
        self.ort.__version__='1.30.0'
        with self.assertRaisesRegex(bge.BgeError,'ORT_RUNTIME_CHANGED'):self.load()
        self.factory.assert_not_called();self.ort.__version__='1.31.0'
        self.session.get_providers=lambda:['CUDAExecutionProvider','CPUExecutionProvider']
        with self.assertRaisesRegex(bge.BgeError,'RUNTIME_IO_CHANGED'):self.load()

    def test_output_dtype_and_per_batch_count_are_closed(self):
        local=self.load();local.warmup()
        for output in (np.ones((2,1),dtype=np.float64),np.ones((3,1),dtype=np.float32)):
            self.session.run.side_effect=None;self.session.run.return_value=[output]
            with self.assertRaisesRegex(bge.BgeError,'OUTPUT_PRECISION_CHANGED'):local.score('q',['a','b'],timeout=40)

    def test_late_kernel_is_discarded_and_never_retried(self):
        local=self.load();local.warmup();self.session.run.reset_mock()
        with patch.object(bge.time,'monotonic',side_effect=[0,0,0,41]):
            with self.assertRaisesRegex(bge.BgeError,'SCORE_DEADLINE'):local.score('q',['a','b'],timeout=40)
        self.session.run.assert_called_once()

    def test_graph_hash_drift_is_detected_before_runtime(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);metadata={}
            for name in ('bge-fp32.onnx','bge-fp32.onnx.data'):
                (root/name).write_bytes(b'aaaa');metadata[name]=dict(bytes=4,sha256=hashlib.sha256(b'aaaa').hexdigest())
            with patch.object(bge,'GRAPH_ROOT',root),patch.object(bge,'GRAPH_FILES',metadata):
                bge.verify_graph_files();(root/'bge-fp32.onnx.data').write_bytes(b'bbbb')
                with self.assertRaisesRegex(bge.BgeError,'GRAPH_HASH_CHANGED'):bge.verify_graph_files()

    def test_resource_phase_boundary_matches_r15_approval(self):
        self.assertEqual((bge.MIN_AVAILABLE_RAM,bge.PRE_WEIGHTS_RAM),(4*1024**3,3*1024**3))
        bge.resource_gate(bge.PRE_WEIGHTS_RAM,phase='PRE_WEIGHTS')
        with self.assertRaisesRegex(bge.BgeError,'PRE_IMPORTS'):bge.resource_gate(bge.PRE_WEIGHTS_RAM)
        with self.assertRaisesRegex(bge.BgeError,'PHASE_INVALID'):bge.resource_gate(bge.MIN_AVAILABLE_RAM,phase='UNKNOWN')
