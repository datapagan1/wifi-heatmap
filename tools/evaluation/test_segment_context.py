import copy
import unittest
from importlib.util import find_spec

from tools.evaluation.segment_context import SEEDS, score, views


class SegmentContextTest(unittest.TestCase):
    def test_declared_fresh_scenes_and_phase_roster(self):
        for seed in SEEDS:
            _, period, poses = views(seed)
            self.assertGreater(period, 3)
            self.assertEqual([phase for phase, _ in poses], ["initial"] * 3 + ["context"] * 3)
        with self.assertRaises(ValueError):
            views(52001)

    @unittest.skipUnless(find_spec("numpy"), "Need NumPy")
    def test_score_distinguishes_alias_without_mutating_prediction(self):
        import numpy as np

        origin, alias = np.eye(4), np.eye(4)
        alias[0, 3] = -4
        prediction = {
            "rows": [
                {"a": 0, "b": 0, "phase": "initial", "candidate": origin.tolist()},
                {"a": 1, "b": 0, "phase": "initial", "candidate": alias.tolist()},
                {"a": 2, "b": 1, "phase": "context", "candidate": None},
            ],
            "applied": False,
        }
        original = copy.deepcopy(prediction)
        report = score(prediction, origin, alias)
        self.assertEqual(report["summary"]["initial"]["correct"], {"pairs": 1, "query_views": 1})
        self.assertEqual(report["summary"]["initial"]["alias"], {"pairs": 1, "query_views": 1})
        self.assertEqual(report["summary"]["context"]["alias"]["pairs"], 0)
        self.assertEqual(prediction, original)
