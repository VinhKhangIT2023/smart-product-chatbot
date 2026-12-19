import json
import os
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from aiu06.authorization import sha
from continuous_demo import models


class ContinuousModelsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        base = Path(self.temp.name)
        root = base/"run"
        root.mkdir()
        self.manifest = root/"manifest.json"
        self.manifest.write_text(json.dumps(dict(
            schema="continuous-demo-v1", approved=True, deployment="REHEARSAL", source_pins={})))
        grant = SimpleNamespace(root=root, path=self.manifest, manifest_sha=sha(self.manifest), _active=Mock())
        self.window = models.ModelWindow(grant)
        patcher = patch.object(models, "ROOT", base)
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_case_is_bound_to_phase_and_consumed_exactly_once(self):
        path = self.window.issue("minilm", "generation", "a"*64, "query")
        with patch.object(models.os, "getppid", return_value=os.getpid()):
            with self.assertRaisesRegex(RuntimeError, "CONTINUOUS_MODEL_CASE_CHANGED"):
                models.verify_case(path, "bge", "generation", "a"*64)
            self.assertFalse(Path(path).with_suffix(".consumed").exists())
            _, deployment, _ = models.verify_case(path, "minilm", "generation", "a"*64)
            self.assertEqual(deployment.name, "REHEARSAL")
            with self.assertRaises(FileExistsError):
                models.verify_case(path, "minilm", "generation", "a"*64)

    def test_stop_marker_prevents_model_admission(self):
        path = self.window.issue("bge", None, "b"*64, "query")
        (self.manifest.parent/"stop.request").write_text("stop")
        with patch.object(models.os, "getppid", return_value=os.getpid()):
            with self.assertRaisesRegex(RuntimeError, "CONTINUOUS_MODEL_CASE_CHANGED"):
                models.verify_case(path, "bge", None, "b"*64)
        self.assertFalse(Path(path).with_suffix(".consumed").exists())
