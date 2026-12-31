import importlib.util
import unittest

from tools.evaluation.tumvi_masked_drift import availability, masked_score, reference_mask


@unittest.skipUnless(
    all(importlib.util.find_spec(x) for x in ("numpy", "scipy")), "Requires numpy/scipy"
)
class MaskedDriftTest(unittest.TestCase):
    def test_strict_bracket_at_epoch_and_no_initialization(self):
        import numpy as np

        epoch = 1_000_000_000_000_000_000
        refs = epoch + np.array([0, 10, 60, 109, 119]) * 1_000_000
        times = epoch + np.array([0, 5, 10, 30, 60, 108, 109, 119, 120]) * 1_000_000
        self.assertEqual(
            reference_mask(times, refs).tolist(),
            [False, True, False, False, True, True, True, False, False],
        )

    def test_mask_gap_and_endpoint_rate(self):
        import numpy as np

        times = np.arange(11) * 1_000_000_000
        mask = np.array([False, True, True, True, True, False, True, True, True, True, False])
        poses = np.tile(np.eye(4), (11, 1, 1))
        poses[:, 0, 3] = 0.1
        requested = []

        def observed_only(q):
            requested.extend(q.tolist())
            return np.zeros((len(q), 3)), np.tile(np.eye(3), (len(q), 1, 1))

        report = masked_score(times, poses, mask, observed_only, [0, 1, 0])
        self.assertEqual(requested, times[mask].tolist())
        self.assertEqual(report["coverage"], 0.8)
        self.assertEqual(report["max_unobserved_span_s"], 2)
        self.assertAlmostEqual(report["rms_over_observed_timestamps"]["position_m"], 0.1)
        self.assertEqual(report["last_observed_end"]["elapsed_s"], 9)
        self.assertAlmostEqual(report["last_observed_end"]["position_m_per_minute"], 2 / 3)
        broken = list(poses[:6]) + [None] * 5
        report = masked_score(times, broken, mask, observed_only, [0, 1, 0])
        self.assertIsNone(report["rms_over_observed_timestamps"])
        self.assertIsNone(report["last_observed_end"])
        self.assertEqual(report["scored"], 4)

    def test_large_gap_suppresses_rms_even_with_high_coverage(self):
        import numpy as np

        times = np.arange(21) * 1_000_000_000
        mask = np.ones(21, dtype=bool)
        mask[0] = False
        mask[8:11] = False
        self.assertEqual(availability(times, mask)["coverage"], 0.85)
        self.assertEqual(availability(times, mask)["max_unobserved_span_s"], 4)
        poses = np.tile(np.eye(4), (21, 1, 1))

        def reference(q):
            return np.zeros((len(q), 3)), np.tile(np.eye(3), (len(q), 1, 1))

        report = masked_score(times, poses, mask, reference, [0, 0, 1])
        self.assertIsNone(report["rms_over_observed_timestamps"])
        self.assertEqual(report["last_observed_end"]["elapsed_s"], 20)
