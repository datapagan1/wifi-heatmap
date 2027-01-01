"""Small contract tests; the native rendered pilot is a separate host run."""

import copy
import unittest
from importlib.util import find_spec

from tools.evaluation.segment_rgbd_pilot import CASES, KEYS, score, sources


class SegmentRgbdPilotTest(unittest.TestCase):
    def test_schedule_has_fixed_gap_and_fresh_development_sources(self):
        for case in CASES:
            a, b = sources(case)
            self.assertEqual(len(a[1]), 61)
            self.assertEqual(len(b[1]), 61)
            self.assertGreater(b[1][0][0] + b[2] - a[1][-1][0], 100_000_000)
            self.assertEqual(len(KEYS[:5]) * len(KEYS[5:]), 25)
        self.assertNotEqual(sources("unrelated")[0][0], sources("unrelated")[1][0])

    @unittest.skipUnless(find_spec("numpy"), "Need NumPy")
    def test_scoring_preserves_prediction_and_unrelated_has_no_reference_transform(self):
        import numpy as np

        identity = np.eye(4)
        prediction = {
            "keys": {"0": {"rgb_ns": 10}, "61": {"rgb_ns": 20}},
            "proposals": [{"a": 0, "b": 61, "relative": identity.tolist(), "inliers": 40}],
            "applied": False,
        }
        original = copy.deepcopy(prediction)
        self.assertIsNone(score(prediction, {}, "unrelated")[0]["error_m_deg"])
        later = identity.copy()
        later[0, 3] = 4
        self.assertEqual(
            score(prediction, {10: identity, 20: later}, "twins")[0]["error_m_deg"], (4.0, 0.0)
        )
        self.assertEqual(prediction, original)
