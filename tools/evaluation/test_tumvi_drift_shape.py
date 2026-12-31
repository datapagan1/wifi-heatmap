import importlib.util
import unittest

from tools.evaluation.tumvi_drift_shape import drift_shape


@unittest.skipUnless(importlib.util.find_spec("numpy"), "Requires numpy")
class DriftShapeTest(unittest.TestCase):
    def test_linear_and_nonmonotonic_components(self):
        import numpy as np

        from tools.reconstruction.eskf import exp_so3

        time = np.arange(5) * 1_000_000_000 + 1_000_000_000_000_000_000
        truth_p = np.zeros((5, 3))
        truth_r = np.tile(np.eye(3), (5, 1, 1))
        poses = np.tile(np.eye(4), (5, 1, 1))
        poses[:, 0, 3] = np.arange(5) * 0.1
        for i in range(5):
            poses[i, :3, :3] = exp_so3([0, i * 0.01, 0])
        score = drift_shape(time, poses, truth_p, truth_r, [0, 1, 0])
        self.assertAlmostEqual(score["position_end_m"], 0.4)
        self.assertAlmostEqual(score["pos_linear_residual_rms_m"], 0)
        self.assertAlmostEqual(score["signed_up_rotation_end_deg"], np.degrees(0.04))
        self.assertAlmostEqual(score["up_linear_residual_rms_deg"], 0)
        self.assertAlmostEqual(score["abs_up_vs_position_error_correlation"], 1)
        self.assertEqual([x["count"] for x in score["quarters"]], [1, 1, 1, 1])
        poses[2, 0, 3] += 0.2
        score = drift_shape(time, poses, truth_p, truth_r, [0, 1, 0])
        self.assertAlmostEqual(score["pos_linear_residual_rms_m"], 0.1)

    def test_incomplete_is_not_a_full_chain(self):
        self.assertEqual(
            drift_shape([0, 1, 2], [None, None, None], None, None, None),
            {"complete": False, "scored": 0},
        )
