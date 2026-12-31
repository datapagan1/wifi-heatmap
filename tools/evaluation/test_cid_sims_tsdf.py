import unittest

from tools.evaluation.cid_sims_depth import native_rays
from tools.evaluation.cid_sims_tsdf import integrate, project
from tools.reconstruction.tsdf import TSDF

try:
    import numpy as np
except ImportError:
    np = None


@unittest.skipIf(np is None, "optional NumPy")
class CalibratedTsdfTest(unittest.TestCase):
    def test_native_distorted_pixels_round_trip(self):
        k, d = [7, 9, 3, 2], [-0.05, 0.035, 0.002, -0.003]
        rays, _ = native_rays(7, 5, k, d)
        v, u = np.indices((5, 7))
        np.testing.assert_array_equal(
            project(rays.reshape(-1, 3), k, d), np.column_stack((u.ravel(), v.ravel()))
        )

    def test_undistorted_reference_support_and_crossings(self):
        a = TSDF((-0.5, -0.5, 0.5), (0.5, 0.5, 2.5), 0.1, 0.25)
        b = TSDF((-0.5, -0.5, 0.5), (0.5, 0.5, 2.5), 0.1, 0.25)
        depth = np.full((9, 11), 1500, dtype=np.uint16)
        depth[1, 1] = 0
        depth[3, 3] = 599
        depth[5, 5] = 6001
        # The scalar reference expects invalid native-range pixels masked to zero.
        masked = np.where((depth >= 600) & (depth <= 6000), depth, 0)
        k = [9, 9, 5, 4]
        intrinsics = dict(zip(("fx", "fy", "cx", "cy"), k))
        for t in (np.zeros(3), np.array([0.13, 0.03, 0.07])):
            matrix = np.eye(4)
            matrix[:3, 3] = -t
            a.integrate(masked.ravel(), 11, 9, intrinsics, matrix.tolist())
            integrate(b, depth, k, np.zeros(4), np.eye(3), t)
        np.testing.assert_array_equal(a.weights, b.weights)
        np.testing.assert_allclose(a.sums, b.sums, atol=2e-7)
        for w in (1, 2):
            np.testing.assert_allclose(
                list(a.surface_points(w)), list(b.surface_points(w)), atol=1e-6
            )

    def test_unknown_no_crossing(self):
        grid = TSDF((-0.2, -0.2, 0.5), (0.2, 0.2, 2), 0.1, 0.25)
        depth = np.full((3, 3), 599, dtype=np.uint16)
        integrate(grid, depth, [4, 4, 1, 1], np.zeros(4), np.eye(3), np.zeros(3))
        self.assertEqual(grid.observed_count(), 0)
        self.assertEqual(list(grid.surface_points()), [])
