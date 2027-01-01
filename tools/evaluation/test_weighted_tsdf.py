import unittest

from tools.evaluation.cid_sims_tsdf import integrate
from tools.evaluation.weighted_tsdf import WeightedTSDF, residual_variance
from tools.reconstruction.tsdf import TSDF

try:
    import numpy as np
except ImportError:
    np = None


def render_corner(origin, bias):
    v, u = np.indices((41, 61))
    rayx = (u - 30) / 50
    rayy = (v - 20) / 50
    x2 = origin + rayx * 2
    y2 = rayy * 2
    x3 = origin + rayx * 3
    y3 = rayy * 3
    d = np.full(u.shape, np.inf)
    front = ((x2 <= -0.25) | (x2 >= 0.25)) & (x2 >= -0.8) & (x2 <= 0.5) & (abs(y2) <= 0.4)
    d[front] = 2
    back = (x3 >= -0.8) & (x3 <= 0.5) & (abs(y3) <= 0.4)
    d[back] = np.minimum(d[back], 3)
    zs = np.divide(0.5 - origin, rayx, out=np.full_like(rayx, np.inf), where=rayx > 0)
    side = (zs >= 0.6) & (zs <= 2) & (abs(rayy * np.where(np.isfinite(zs), zs, 0)) <= 0.4)
    d[side] = np.minimum(d[side], zs[side])
    finite = np.isfinite(d)
    raster = np.zeros(d.shape, np.uint16)
    raster[finite] = np.rint(d[finite] * 1000 + bias).astype(np.uint16)
    return raster


def rect_distance(points, lo, hi):
    return np.linalg.norm(np.maximum(np.maximum(lo - points, points - hi), 0), axis=1)


@unittest.skipIf(np is None, "optional NumPy")
class WeightedTsdfTest(unittest.TestCase):
    def test_variance_range_and_orientation_lever_arm(self):
        variance = residual_variance(
            np.array([1.0, 4.0, 4.0]),
            np.array([[0, 0, 1], [0, 0, 4], [2, 0, 4]]),
        )
        np.testing.assert_allclose(
            variance,
            [0.013**2 + 0.02**2, 0.058**2 + 0.02**2, 0.058**2 + 0.02**2 + 4 * np.deg2rad(0.5) ** 2],
        )

    def test_counts_match_equal_reference_and_no_fake_support(self):
        dimensions = ((-0.5, -0.5, 0.5), (0.5, 0.5, 2.5), 0.1, 0.25)
        equal, weighted = TSDF(*dimensions), WeightedTSDF(*dimensions)
        k, d, r, t = [9, 9, 5, 4], np.zeros(4), np.eye(3), np.zeros(3)
        depth = np.full((9, 11), 1500, dtype=np.uint16)
        depth[1, 1], depth[3, 3], depth[5, 5] = 0, 599, 6001
        for frame in range(2):
            integrate(equal, depth, k, d, r, t)
            weighted.integrate(frame, depth, k, d, r, t)
            np.testing.assert_array_equal(weighted.counts, equal.weights)
            if frame == 0:
                self.assertEqual(list(weighted.surface_points(2)), [])
        np.testing.assert_allclose(
            list(weighted.surface_points(2)), list(equal.surface_points(2)), atol=1e-6
        )
        with self.assertRaisesRegex(ValueError, "increase"):
            weighted.integrate(1, depth, k, d, r, t)

    def test_near_bias_can_help_or_harm(self):
        dimensions = ((-0.25, -0.25, 1.5), (0.25, 0.25, 2.5), 0.05, 0.25)
        k, d, r = [50, 50, 15, 15], np.zeros(4), np.eye(3)
        outputs = []
        for near_bias, far_bias in ((20, 150), (150, 20)):
            equal, weighted = TSDF(*dimensions), WeightedTSDF(*dimensions)
            for i, (z, bias) in enumerate(((0, near_bias), (-2, far_bias))):
                t = np.array([0, 0, z])
                depth = np.full((31, 31), (2 - z) * 1000 + bias, dtype=np.uint16)
                integrate(equal, depth, k, d, r, t)
                weighted.integrate(i, depth, k, d, r, t)
            np.testing.assert_array_equal(weighted.counts, equal.weights)
            errors = [
                float(np.median(np.abs(np.asarray(list(points))[:, 2] - 2)))
                for points in (equal.surface_points(2), weighted.surface_points(2))
            ]
            outputs.append(errors)
        np.testing.assert_allclose(outputs, [[0.085, 0.04286], [0.085, 0.12364]], atol=0.0001)
        self.assertLess(outputs[0][1], outputs[0][0])
        self.assertGreater(outputs[1][1], outputs[1][0])

    def test_corner_opening_counts_and_negative_bias_result(self):
        dimensions = ((-0.8, -0.4, 0.6), (0.6, 0.4, 3.3), 0.05, 0.25)
        rectangles = (
            ((-0.8, -0.4, 2), (-0.25, 0.4, 2)),
            ((0.25, -0.4, 2), (0.5, 0.4, 2)),
            ((-0.8, -0.4, 3), (0.5, 0.4, 3)),
            ((0.5, -0.4, 0.6), (0.5, 0.4, 2)),
        )
        for biases in ((0, 0), (20, 150)):
            equal, weighted = TSDF(*dimensions), WeightedTSDF(*dimensions)
            for i, (origin, bias) in enumerate(zip((-0.15, 0.15), biases)):
                depth = render_corner(origin, bias)
                k, d, r, t = [50, 50, 30, 20], np.zeros(4), np.eye(3), np.array([origin, 0, 0])
                integrate(equal, depth, k, d, r, t)
                weighted.integrate(i, depth, k, d, r, t)
            np.testing.assert_array_equal(weighted.counts, equal.weights)
            precisions, counts, medians, tails = [], [], [], []
            for grid in (equal, weighted):
                points = np.asarray(list(grid.surface_points(2)))
                gap = (abs(points[:, 0]) < 0.15) & (abs(points[:, 2] - 2) < 0.1)
                self.assertEqual(int(gap.sum()), 0)
                distances = np.min(
                    np.stack(
                        [rect_distance(points, np.array(lo), np.array(hi)) for lo, hi in rectangles]
                    ),
                    axis=0,
                )
                precisions.append(float(np.mean(distances <= 0.05)))
                counts.append(len(points))
                medians.append(float(np.median(distances)))
                tails.append(float(np.percentile(distances, 90)))
            if biases == (0, 0):
                self.assertEqual(counts, [826, 826])
                np.testing.assert_allclose(precisions, [0.8886, 0.8886], atol=0.005)
                np.testing.assert_allclose(medians, [0, 0], atol=0.001)
                np.testing.assert_allclose(tails, [0.075, 0.075], atol=0.001)
            else:
                self.assertEqual(counts, [986, 1022])
                np.testing.assert_allclose(precisions, [0.4442, 0.4286], atol=0.005)
                np.testing.assert_allclose(medians, [0.085, 0.08152], atol=0.001)
                np.testing.assert_allclose(tails, [0.085, 0.125], atol=0.001)
                self.assertLess(precisions[1], precisions[0])


if __name__ == "__main__":
    unittest.main()
