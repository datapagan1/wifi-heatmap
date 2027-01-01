import unittest

from tools.evaluation import stereo_timing as timing


class StereoTimingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import numpy as np
            import scipy.spatial.transform  # noqa: F401
        except ImportError:
            raise unittest.SkipTest("NumPy/SciPy required") from None
        cls.np = np

    def test_shared_jitter_whitening_matches_full_covariance(self):
        np = self.np
        rng = np.random.default_rng(42)
        h = rng.normal(size=(12, 3))
        y = rng.normal(size=12)
        sigma, jitter = 0.25, 0.3
        r = sigma**2 * np.eye(len(y)) + jitter**2 * np.outer(h[:, 0], h[:, 0])
        white_h, white_y = timing.whiten(h, y, sigma, jitter)
        np.testing.assert_allclose(white_h.T @ white_h, h.T @ np.linalg.solve(r, h))
        np.testing.assert_allclose(white_h.T @ white_y, h.T @ np.linalg.solve(r, y))

    def test_rotation_and_baseline_conventions(self):
        np = self.np
        points = np.array([[0.0, 0.0, 1.0], [0.0, 0.0, 2.0]])
        p = timing.project(points, [0, 0, 0], 0, 900, 0.015)
        np.testing.assert_allclose(p, [[-13.5, 0], [-6.75, 0]])
        rotated = timing.project(points, [0, 0.5, 0], 10, 900, 0.015)
        self.assertTrue(np.all(rotated[:, 0] < p[:, 0]))

    def test_excited_motion_recovers_offset_and_tracks_lens_shift(self):
        for seed in (0, 1, 2):
            r = timing.study(seed, "excited")
            self.assertEqual(r["status"], "estimated")
            self.assertEqual(r["evaluation_frames"], 120)
            self.assertLess(r["state_rms_error_ms_px"][0], 0.25)
            self.assertLess(r["metrics"]["kalman"]["rms_px"], 0.2)
            self.assertLess(r["metrics"]["kalman"]["rms_px"], r["metrics"]["uncorrected"]["rms_px"])

    def test_noisy_stationary_and_narrow_constant_motion_refused(self):
        for motion in ("stationary", "narrow_constant"):
            for seed in (0, 1, 2):
                result = timing.study(seed, motion)
                self.assertEqual(result["status"], "unobservable")
                self.assertNotIn("final_state_ms_px", result)

    def test_offset_uncertainty_remains_calibrated_with_shift_drift(self):
        from dataclasses import replace

        np = self.np
        # The static batch covariance gave >2-sigma errors in 87% of faster
        # shift-walk runs. Check both cases with a broad sample tolerance.
        for shift in (0.015, 0.1):
            config = replace(timing.Config(), shift_walk_px=shift)
            z = np.array(
                [
                    timing.study(seed, "excited", config)["final_standardized_error"][0]
                    for seed in range(30)
                ]
            )
            rms = np.sqrt(np.mean(z**2))
            self.assertGreater(rms, 0.5)
            self.assertLess(rms, 1.6)
            self.assertLessEqual(np.mean(np.abs(z) > 2), 0.2)
