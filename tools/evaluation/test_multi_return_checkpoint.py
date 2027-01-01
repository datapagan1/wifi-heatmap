import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.evaluation import multi_return_checkpoint as runner


class MultiReturnCheckpointTest(unittest.TestCase):
    def test_graph_checkpoint_resumes_exact_record_and_rejects_tamper(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with (
                patch.object(runner, "inputs", return_value=([], [], [[1]], [{}] * 4)),
                patch.object(runner, "fingerprint", return_value={"protocol": "test"}),
                patch.object(
                    runner.oracle.revisit_graph, "solve_graph", return_value={"status": "ok"}
                ) as solve,
            ):
                a = runner.graph_checkpoint(root, 55000, 1000, 1)
                b = runner.graph_checkpoint(root, 55000, 1000, 1)
                self.assertEqual(a, b)
                self.assertEqual(solve.call_count, 1)
                path = root / "55000-1000-1.json"
                record = json.loads(path.read_text())
                record["payload"]["graph"]["status"] = "tampered"
                path.write_text(json.dumps(record))
                with self.assertRaises(ValueError):
                    runner.graph_checkpoint(root, 55000, 1000, 1)
                self.assertEqual(solve.call_count, 1)

    def test_complete_roster_required_before_score(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.assertEqual(len(runner.roster(root)), 36)
            with (
                patch.object(runner, "inputs", return_value=([], [], [[1]], [{}] * 4)),
                patch.object(runner, "fingerprint", return_value={"protocol": "test"}),
                self.assertRaises(FileNotFoundError),
            ):
                runner.verified_predictions(root)
