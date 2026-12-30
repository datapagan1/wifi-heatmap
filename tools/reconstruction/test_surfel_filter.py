import importlib.util
import unittest

from tools.reconstruction.surfel_filter import SurfelMap, benchmark, fuse, point_and_covariance


@unittest.skipUnless(importlib.util.find_spec("numpy"), "Optional NumPy required")
class SurfelFilterTest(unittest.TestCase):
    def test_information_and_covariance_intersection_have_expected_uncertainty(self):
        import numpy as np

        a = np.array([0.0, 0.0, 0.0])
        b = np.array([2.0, 0.0, 0.0])
        p = np.diag([0.04, 0.02, 0.01])
        for method, expected in (("independent", p / 2), ("ci", p)):
            mean, cov = fuse(a, p, b, p, mode=method)
            np.testing.assert_allclose(mean, [1, 0, 0])
            np.testing.assert_allclose(cov, expected)
        # One-dimensional unequal noise embedded in 3D: likelihood weights
        # are not a heuristic confidence score.
        mean, cov = fuse(a, np.eye(3), b, np.eye(3) * 4, mode="independent")
        np.testing.assert_allclose(mean, [0.4, 0, 0])
        np.testing.assert_allclose(cov, np.eye(3) * 0.8)
        with self.assertRaisesRegex(ValueError, "positive definite"):
            fuse(a, np.diag([1, 1, 0]), b, p, mode="ci")

    def test_projection_covariance_with_camera_rotation_and_lever_arm(self):
        import numpy as np

        k = dict(fx=50, fy=50, cx=0, cy=0)
        # A camera at (1,2,3) rotated +90 degrees around Y.
        r = np.array([[0, 0, 1], [0, 1, 0], [-1, 0, 0]], dtype=float)
        t = np.array([1.0, 2.0, 3.0])
        pose = np.zeros((6, 6))
        pose[4, 4] = 0.01  # world y-axis rotation perturbs world z by -2 radians^-1.
        ray = np.diag([0.25, 0.25, 0.04])
        mean, cov = point_and_covariance(0, 0, 2, k, r, t, ray, pose)
        np.testing.assert_allclose(mean, [3, 2, 3])
        np.testing.assert_allclose(cov, np.diag([0.04, 0.0004, 0.0404]), atol=1e-12)
        with self.assertRaisesRegex(ValueError, "proper rigid"):
            point_and_covariance(0, 0, 2, k, np.diag([-1, 1, 1]), t, ray, pose)
        with self.assertRaisesRegex(ValueError, "positive semidefinite"):
            point_and_covariance(0, 0, 2, k, r, t, ray, -np.eye(6))

    def test_orientation_depth_gates_and_per_frame_conflict(self):
        import numpy as np

        p = np.eye(3) * 0.0025
        n = [0, 0, 1]
        mapper = SurfelMap(mode="ci", radius=0.15, max_normal_offset=0.03)
        mapper.add_frame(0, [([0, 0, 0], p, n), ([0, 0, 0.10], p, n), ([0.4, 0, 0], p, [0, 0, -1])])
        mapper.add_frame(
            1,
            [
                ([0, 0, 0.005], p, n),
                ([0.005, 0, 0.009], p, n),
                ([0, 0, 0.102], p, n),
                ([0.4, 0, 0.004], p, n),
            ],
        )
        self.assertEqual(
            mapper.counts, dict(frames=2, observations=7, matched=2, new=4, conflicts=1)
        )
        self.assertEqual(len(mapper.supported()), 2)
        # Two thin parallel surfaces remain distinct; opposite-facing point
        # cannot match just because it has the same location.
        self.assertLess(mapper.surfels[0].point[2], 0.01)
        self.assertGreater(mapper.surfels[1].point[2], 0.09)
        np.testing.assert_allclose(mapper.surfels[0].covariance, p)
        with self.assertRaisesRegex(ValueError, "increasing"):
            mapper.add_frame(1, [])
        before = dict(mapper.counts)
        with self.assertRaisesRegex(ValueError, "Degenerate"):
            mapper.add_frame(2, [([0, 0, 0], p, [0, 0, 0])])
        self.assertEqual(mapper.counts, before)

    def test_separate_epochs_are_not_implicitly_fused(self):
        import numpy as np

        mapper = SurfelMap(mode="independent")
        p = np.eye(3) * 0.001
        mapper.add_frame(0, [([0, 0, 0], p, [0, 0, 1])])
        mapper.add_frame(1, [([0.001, 0, 0], p, [0, 0, 1])])
        np.testing.assert_allclose(mapper.supported()[0].covariance, p / 2)
        # A valid new map must be explicitly constructed for another segment.
        new_map = SurfelMap(mode="independent")
        new_map.add_frame(0, [([0, 0, 0], p, [0, 0, 1])])
        self.assertEqual(new_map.supported(), [])


@unittest.skipUnless(
    all(importlib.util.find_spec(m) for m in ("numpy", "scipy")), "Optional NumPy/SciPy required"
)
class SurfelBenchmarkTest(unittest.TestCase):
    def test_controlled_parallel_wall_opening_and_uncertainty(self):
        result = benchmark(seed=20261230, shared_sigma=0.03, frames=4)
        self.assertTrue(result["oracle_normals"])
        self.assertEqual(result["known_points"], 352)
        for metrics in result["results"].values():
            self.assertGreater(metrics["precision_5cm"], 0.95)
            self.assertGreater(metrics["coverage_5cm"], 0.9)
            self.assertEqual(metrics["doorway_points"], 0)
            self.assertEqual(
                metrics["observations"], metrics["matched"] + metrics["new"] + metrics["conflicts"]
            )
        self.assertGreater(
            result["results"]["ci"]["normal_sigma_median_m"],
            result["results"]["independent"]["normal_sigma_median_m"],
        )


if __name__ == "__main__":
    unittest.main()
