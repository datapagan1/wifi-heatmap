import unittest
from importlib.util import find_spec

from tools.evaluation.gap_alignment_bound import mean_sphere_bound, point_bounds


@unittest.skipUnless(find_spec("numpy") and find_spec("scipy"), "Need NumPy and SciPy")
class GapAlignmentBoundTest(unittest.TestCase):
    def test_pure_translation_and_rotation(self):
        import numpy as np

        mean = np.eye(4)
        covariance = np.diag([0.04, 0.01, 0.01, 0, 0, 0])
        points = np.array([[0, 0, 0], [5, 0, 0]])
        np.testing.assert_allclose(point_bounds(mean, mean, covariance, points, gate=1), 0.2)
        covariance = np.diag([0, 0, 0, 0.01, 0.01, 0.01])
        bound = 10 * np.sin(0.05)
        np.testing.assert_allclose(point_bounds(mean, mean, covariance, points, gate=1), [0, bound])
        self.assertAlmostEqual(mean_sphere_bound(mean, covariance, 5, gate=1), bound)

    def test_bound_contains_correlated_ellipsoid_sampled_poses(self):
        import numpy as np
        from scipy.spatial.transform import Rotation

        rng = np.random.default_rng(42)
        mean, candidate = np.eye(4), np.eye(4)
        mean[:3, 3] = [1, 0.4, -0.5]
        mean[:3, :3] = Rotation.from_euler("y", 25, degrees=True).as_matrix()
        candidate[:3, 3] = [0.8, 0.3, -0.4]
        candidate[:3, :3] = Rotation.from_euler("z", 10, degrees=True).as_matrix()
        factor = rng.normal(0, 0.05, (6, 6))
        cov = factor @ factor.T
        points = rng.normal(0, 3, (20, 3))
        bound = point_bounds(mean, candidate, cov, points, gate=1)
        mapped = (points - candidate[:3, 3]) @ candidate[:3, :3]
        for _ in range(100):
            direction = rng.normal(size=6)
            delta = factor @ (direction / np.linalg.norm(direction))
            r = mean[:3, :3] @ Rotation.from_rotvec(delta[3:]).as_matrix()
            t = mean[:3, 3] + delta[:3]
            error = np.linalg.norm((points - t) @ r - mapped, axis=1)
            self.assertTrue(np.all(error <= bound + 1e-12))

    def test_invalid_covariance_refused(self):
        import numpy as np

        with self.assertRaises(ValueError):
            point_bounds(np.eye(4), np.eye(4), -np.eye(6), [[0, 0, 0]])
