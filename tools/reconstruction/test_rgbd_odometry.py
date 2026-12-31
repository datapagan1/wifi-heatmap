import unittest

from tools.reconstruction.rgbd_chain import calibration
from tools.reconstruction.rgbd_odometry import adjacent_factor, depth_at, solve_factor


class RGBDOdometryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import cv2
            import numpy as np
        except ImportError:
            raise unittest.SkipTest("OpenCV or NumPy unavailable") from None
        cls.cv = cv2
        cls.np = np

    def fixture(self, r=None, t=None):
        cv, np = self.cv, self.np
        cal, _ = calibration("freiburg1_room")
        fx, fy, cx, cy = cal["intrinsics_fx_fy_cx_cy"]
        k = np.array([[fx, 0, cx], [0, fy, cy], [0, 0, 1.0]])
        d = np.array(cal["distortion_k1_k2_p1_p2_k3"])
        points = np.array(
            [
                [x * z, y * z, z]
                for i, x in enumerate(np.linspace(-0.38, 0.38, 8))
                for j, y in enumerate(np.linspace(-0.28, 0.28, 6))
                for z in [2 + ((i + j) % 3) * 0.2]
            ]
        )
        r = np.array([0.008, -0.013, 0.005] if r is None else r, dtype=float)
        t = np.array([0.025, 0.01, -0.015] if t is None else t, dtype=float)
        before = cv.projectPoints(points, np.zeros(3), np.zeros(3), k, d)[0].reshape(-1, 2)
        after = cv.projectPoints(points, r, t, k, d)[0].reshape(-1, 2)
        q = points @ cv.Rodrigues(r)[0].T + t
        depths = []
        for pixels, z in ((before, points[:, 2]), (after, q[:, 2])):
            image = np.zeros((480, 640), dtype=np.uint16)
            for (px, py), dist in zip(pixels, z):
                x, y = np.floor(np.array([px, py]) + 0.5).astype(int)
                image[y - 1 : y + 2, x - 1 : x + 2] = round(dist * 5000)
            depths.append(image)
        return cal, before, after, depths, r, t

    def test_distorted_metric_pose_recovers_known_motion(self):
        cal, a, b, depths, r, t = self.fixture()
        pose, m = solve_factor(a, b, *depths, cal)
        self.assertIsNone(m["reason"])
        self.assertEqual(m["inliers"], len(a))
        self.np.testing.assert_allclose(pose[:3, :3], self.cv.Rodrigues(r)[0], atol=2e-6)
        self.np.testing.assert_allclose(pose[:3, 3], t, atol=2e-6)

    def test_inconsistent_target_depth_refused(self):
        cal, a, b, depths, _, _ = self.fixture()
        depths[1][depths[1] > 0] += 2000
        pose, m = solve_factor(a, b, *depths, cal)
        self.assertIsNone(pose)
        self.assertEqual(m["reason"], "depth_reprojection_rejected")

    def test_native_neighbour_discontinuity_missing_or_outside(self):
        np = self.np
        image = np.full((10, 10), 10000, dtype=np.uint16)
        image[3, 4] = 0
        image[6, 5] = 12000
        out = depth_at(image, [[2, 2], [4, 4], [5, 5], [0, 0], [float("nan"), 4]], 1 / 5000)
        self.assertEqual(out[0], 2.0)
        self.assertTrue(np.isnan(out[1:]).all())

    def test_concentrated_support_refuses_even_exact_matches(self):
        cal, _ = calibration("freiburg3_long_office_household")
        np = self.np
        depth = np.full((480, 640), 10000, dtype=np.uint16)
        pixels = np.array(
            [[x, y] for x in range(300, 330, 5) for y in range(220, 250, 5)], dtype=float
        )
        pose, metrics = solve_factor(pixels, pixels, depth, depth, cal)
        self.assertIsNone(pose)
        self.assertEqual(metrics["reason"], "concentrated_support")

    def test_line_and_patch_with_stray_corners_refuse_noise(self):
        cal, _ = calibration("freiburg3_long_office_household")
        np = self.np
        depth = np.full((480, 640), 10000, dtype=np.uint16)
        line = np.column_stack((np.linspace(70, 570, 50), np.linspace(40, 440, 50)))
        patch = np.array(
            [[x, y] for x in range(300, 330, 5) for y in range(220, 250, 5)], dtype=float
        )
        patch = np.vstack([patch, [70, 40], [570, 440]])
        rng = np.random.default_rng(42)
        for points in (line, patch):
            for _ in range(100):
                target = points + [5.354, 0] + rng.normal(0, 0.3, points.shape)
                pose, m = solve_factor(points, target, depth, depth, cal)
                self.assertIsNone(pose)
                self.assertEqual(m["reason"], "concentrated_support")
                self.assertLess(m["weak_axis_spread"], 0.03)

    def test_implausible_native_translation_and_rotation_refuse(self):
        for r, t in (([0, 0, 0], [0.20, 0, 0]), ([0, 0, 0.22], [0.01, 0, 0])):
            cal, a, b, depths, _, _ = self.fixture(r, t)
            pose, m = solve_factor(a, b, *depths, cal)
            self.assertIsNone(pose)
            self.assertEqual(m["reason"], "implausible_native_motion")

    def test_adjacent_flow_translation(self):
        cv, np = self.cv, self.np
        cal, _ = calibration("freiburg3_long_office_household")
        fx = cal["intrinsics_fx_fy_cx_cy"][0]
        rng = np.random.default_rng(42)
        image = rng.integers(0, 256, (480, 640), dtype=np.uint8)
        image = cv.GaussianBlur(image, (5, 5), 1.0)
        shifted = cv.warpAffine(image, np.array([[1.0, 0.0, 4.0], [0.0, 1.0, 0.0]]), (640, 480))
        depth = np.full(image.shape, 10000, dtype=np.uint16)
        pose, metrics = adjacent_factor(image, shifted, depth, depth, cal)
        self.assertIsNone(metrics["reason"])
        self.assertGreater(metrics["inliers"], 100)
        np.testing.assert_allclose(pose[:3, 3], [4 * 2 / fx, 0, 0], atol=0.001)
        np.testing.assert_allclose(pose[:3, :3], np.eye(3), atol=0.001)

    def test_blank_or_missing_depth_refuses(self):
        cal, _ = calibration("freiburg1_room")
        gray = self.np.zeros((480, 640), dtype=self.np.uint8)
        depth = self.np.full(gray.shape, 10000, dtype=self.np.uint16)
        pose, m = adjacent_factor(gray, gray, depth, depth, cal)
        self.assertIsNone(pose)
        self.assertEqual(m["reason"], "too_few_depth_tracks")
