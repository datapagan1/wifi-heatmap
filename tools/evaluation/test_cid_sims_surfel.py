import unittest

from tools.evaluation.cid_sims_depth import native_rays
from tools.evaluation.cid_sims_surfel import covariance, sample_observations
from tools.reconstruction.surfel_filter import point_and_covariance

try:
    import numpy as np
except ImportError:
    np = None


@unittest.skipIf(np is None, "optional NumPy")
class CalibratedSurfelTest(unittest.TestCase):
    def test_native_sampling_and_normal_orientation(self):
        rays, _ = native_rays(64, 64, [50, 50, 16, 16], [0, 0, 0, 0])
        depth = np.full((64, 64), 1000, np.uint16)
        obs = list(sample_observations(depth, rays, np.eye(3), np.array([1, 2, 3])))
        self.assertEqual(len(obs), 4)
        np.testing.assert_allclose(obs[0][0], [1, 2, 4])
        np.testing.assert_allclose(obs[0][2], [0, 0, -1])
        self.assertTrue(np.linalg.eigvalsh(obs[0][1]).min() > 0)
        depth[16, 18] = 1200
        self.assertEqual(len(list(sample_observations(depth, rays, np.eye(3), np.zeros(3)))), 3)
        depth[48, 46] = 599
        self.assertEqual(len(list(sample_observations(depth, rays, np.eye(3), np.zeros(3)))), 2)

    def test_undistorted_covariance_matches_reference(self):
        k = [50, 60, 16, 16]
        rays, _ = native_rays(64, 64, k, [0, 0, 0, 0])
        z, u, v = 2.0, 48, 16
        rotation = np.array([[0, -1, 0], [1, 0, 0], [0, 0, 1]])
        _, expected = point_and_covariance(
            u,
            v,
            z,
            dict(zip(("fx", "fy", "cx", "cy"), k)),
            rotation,
            np.zeros(3),
            np.diag([1, 1, (0.01 + 0.003 * z * z) ** 2]),
            np.diag([0.02**2] * 3 + [np.deg2rad(0.5) ** 2] * 3),
        )
        np.testing.assert_allclose(covariance(rays, z, u, v, rotation), expected, atol=1e-12)
