import unittest

from tools.reconstruction.revisit_graph import Scales, exp_se3, log_se3, solve_graph


class GraphTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import numpy as np
            import scipy.optimize  # noqa: F401
        except ImportError:
            raise unittest.SkipTest("NumPy/SciPy unavailable") from None
        cls.np = np

    def scales(self):
        return Scales(0.05, 0.04, 0.05, 0.04, 3.0, 10.0, 0.02, 0.02)

    def pose(self, x, yaw=0):
        result = exp_se3([0, 0, 0, 0, 0, yaw])
        result[0, 3] = x
        return result.tolist()

    def loop(self, i, j, x, group=0, inliers=50):
        return dict(
            reason=None,
            earlier=i,
            later=j,
            group=group,
            inliers=inliers,
            median_inlier_error_px=0.5,
            later_in_earlier=self.pose(x),
        )

    def test_exp_log_proper_translation_rotation(self):
        np = self.np
        for xi in (
            [1.0, 2.0, 3.0, 1e-10, 0, 0],
            [0.2, -0.3, 0.5, 0.3, -0.4, 0.8],
            [0.1, 0.0, 0.2, 0.0, 3.13, 0.0],
        ):
            np.testing.assert_allclose(log_se3(exp_se3(xi)), xi, atol=1e-8)
            np.testing.assert_allclose(exp_se3(log_se3(exp_se3(xi))), exp_se3(xi), atol=1e-8)

    def test_empty_groups_preserve_exact_poses(self):
        poses = [self.pose(0), None, self.pose(0.2), None]
        for method in ("huber", "switchable"):
            result = solve_graph(poses, [1, 2, 3, 4], [], self.scales(), method=method)
            self.assertEqual(result["poses"], poses)
            self.assertEqual(result["status"], "no_accepted_group")

    def test_exact_loop_stays_fixed_and_group_counted_once(self):
        np = self.np
        poses = [self.pose(x) for x in (0, 0.25, 0.5, 0.25, 0)]
        result = solve_graph(
            poses,
            [1_000_000_000 + i * 1_000_000_000 for i in range(5)],
            [self.loop(0, 4, 0, inliers=90), self.loop(0, 3, 0.25, inliers=40)],
            self.scales(),
            method="huber",
            shared_bias=True,
        )
        self.assertEqual(result["status"], "candidate")
        self.assertEqual(len(result["selected"]), 1)
        self.assertEqual(result["selected"][0]["later"], 4)
        np.testing.assert_allclose(result["poses"], poses, atol=1e-8)

    def test_smooth_drift_improves_synthetic_loop_with_missing_key(self):
        np = self.np
        exact = [0, 0.25, 0.5, 0.75, 1, 0.75, 0.5, 0.25, 0]
        poses = [
            self.pose(x + 0.025 * i, 0.03 * i) if i != 3 else None for i, x in enumerate(exact)
        ]
        times = [1_000_000_000 + i * 1_000_000_000 for i in range(len(poses))]
        for method in ("huber", "switchable"):
            result = solve_graph(
                poses, times, [self.loop(0, 8, 0)], self.scales(), method=method, shared_bias=True
            )
            self.assertEqual(result["status"], "candidate")
            self.assertEqual(result["poses"][0], poses[0])
            self.assertIsNone(result["poses"][3])
            self.assertTrue(result["selected"][0]["applied"])
            self.assertLess(abs(result["poses"][-1][0][3]), 0.08)
            baseline = np.array([p[0][3] - x for p, x in zip(poses, exact) if p is not None])
            corrected = np.array(
                [p[0][3] - x for p, x in zip(result["poses"], exact) if p is not None]
            )
            self.assertLess(np.linalg.norm(corrected), np.linalg.norm(baseline))

    def test_reject_shifted_anchor_and_missing_endpoint(self):
        times = [1_000_000_000, 2_000_000_000, 3_000_000_000]
        for poses in (
            [None, self.pose(0), self.pose(0)],
            [self.pose(0.2), None, self.pose(0)],
            [self.pose(0), None, self.pose(0)],
        ):
            with self.assertRaises(ValueError):
                solve_graph(poses, times, [self.loop(0, 1, 0)], self.scales(), method="huber")

    def test_false_group_switch_refusal_leaves_exact_path(self):
        poses = [self.pose(x) for x in (0, 0.25, 0.5, 0.25, 0)]
        times = [1_000_000_000 * (i + 1) for i in range(len(poses))]
        proposal = [self.loop(0, 4, 1.2)]
        for bias in (False, True):
            switched = solve_graph(
                poses, times, proposal, self.scales(), method="switchable", shared_bias=bias
            )
            self.assertEqual(switched["status"], "all_switches_refused")
            self.assertEqual(switched["poses"], poses)
            self.assertLess(switched["selected"][0]["switch"], 0.5)
            self.assertFalse(switched["selected"][0]["applied"])
        robust = solve_graph(poses, times, proposal, self.scales(), method="huber")
        self.assertEqual(robust["status"], "candidate")
        self.assertGreater(abs(robust["poses"][-1][0][3]), 0.1)

    def test_overlapping_groups_rejected(self):
        poses = [self.pose(x) for x in range(7)]
        times = [1_000_000_000 * (i + 1) for i in range(len(poses))]
        with self.assertRaisesRegex(ValueError, "Overlapping"):
            solve_graph(
                poses,
                times,
                [self.loop(0, 3, 3, group=0), self.loop(3, 6, 3, group=1)],
                self.scales(),
                method="huber",
            )
