import unittest

from tools.reconstruction.revisit_graph import (
    Scales,
    adjoint,
    exp_se3,
    innovation_squared,
    log_se3,
    solve_graph,
)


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
        return Scales(0.05, 0.04, 0.05, 0.04, 16.8)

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
        import json

        result = solve_graph(poses, [1, 2, 3, 4], [], self.scales())
        self.assertEqual(json.dumps(result["poses"]), json.dumps(poses))
        self.assertEqual(result["status"], "no_accepted_group")

    def test_exact_loop_stays_fixed_and_group_counted_once(self):
        np = self.np
        poses = [self.pose(x) for x in (0, 0.25, 0.5, 0.25, 0)]
        result = solve_graph(
            poses,
            [1_000_000_000 + i * 1_000_000_000 for i in range(5)],
            [self.loop(0, 4, 0, inliers=90), self.loop(0, 3, 0.25, inliers=40)],
            self.scales(),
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
        result = solve_graph(poses, times, [self.loop(0, 8, 0)], self.scales())
        self.assertEqual(result["status"], "candidate")
        self.assertEqual(result["poses"][0], poses[0])
        self.assertIsNone(result["poses"][3])
        self.assertTrue(result["selected"][0]["applied"])
        self.assertLess(abs(result["poses"][-1][0][3]), 0.08)
        baseline = np.array([p[0][3] - x for p, x in zip(poses, exact) if p is not None])
        corrected = np.array([p[0][3] - x for p, x in zip(result["poses"], exact) if p is not None])
        self.assertLess(np.linalg.norm(corrected), np.linalg.norm(baseline))

    def test_reject_shifted_anchor_and_missing_endpoint(self):
        times = [1_000_000_000, 2_000_000_000, 3_000_000_000]
        for poses in (
            [None, self.pose(0), self.pose(0)],
            [self.pose(0.2), None, self.pose(0)],
            [self.pose(0), None, self.pose(0)],
        ):
            with self.assertRaises(ValueError):
                solve_graph(poses, times, [self.loop(0, 1, 0)], self.scales())

    def test_long_wrong_loops_refused_or_harm_within_gate(self):
        import json

        # Real recognizer requires at least 20s; exact out-and-back baseline.
        poses = [self.pose(0.25 * min(i, 20 - i)) for i in range(21)]
        times = [1_000_000_000 * (i + 1) for i in range(len(poses))]
        refused = solve_graph(poses, times, [self.loop(0, 20, 1.2)], self.scales())
        self.assertEqual(refused["status"], "all_innovations_refused")
        self.assertEqual(json.dumps(refused["poses"]), json.dumps(poses))
        self.assertGreater(refused["selected"][0]["innovation_squared"], 16.8)
        self.assertFalse(refused["selected"][0]["applied"])
        # A plausible false closure is not fixed by a statistical gate; score its harm.
        applied = solve_graph(poses, times, [self.loop(0, 20, 0.4)], self.scales())
        self.assertEqual(applied["status"], "candidate")
        self.assertTrue(applied["selected"][0]["applied"])
        self.assertGreater(abs(applied["poses"][-1][0][3]), 0.3)

    def test_adjoint_and_transport(self):
        np = self.np
        z = exp_se3([1, 0, 0, 0.1, 0.2, 0.3])
        xi = np.array([0.1, 0.2, -0.3, 0.05, 0.03, 0.02])
        np.testing.assert_allclose(
            z @ exp_se3(xi) @ np.linalg.inv(z), exp_se3(adjoint(z) @ xi), atol=1e-9
        )
        local, loop = np.array([0.05] * 3 + [0.04] * 3), np.array([0.05] * 3 + [0.04] * 3)
        edges = [(np.eye(4), 2), (np.eye(4), 3)]
        self.assertAlmostEqual(
            innovation_squared(edges, rigid_pose := np.array(self.pose(0.3)), local, loop),
            0.3**2 / (6 * 0.05**2),
        )
        # A translated second edge couples preceding rotation variance into translation.
        edges = [(np.eye(4), 2), (np.array(self.pose(2)), 3)]
        measurement = np.array(self.pose(2))
        measurement[1, 3] = 0.3
        self.assertLess(
            innovation_squared(edges, measurement, local, loop),
            innovation_squared([(np.eye(4), 5)], rigid_pose, local, loop),
        )

    def test_overlapping_groups_rejected(self):
        poses = [self.pose(x) for x in range(7)]
        times = [1_000_000_000 * (i + 1) for i in range(len(poses))]
        with self.assertRaisesRegex(ValueError, "Overlapping"):
            solve_graph(
                poses,
                times,
                [self.loop(0, 3, 3, group=0), self.loop(3, 6, 3, group=1)],
                self.scales(),
            )
