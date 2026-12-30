import importlib.util
import unittest

from tools.reconstruction.eskf import (
    ESKF,
    PositionCV,
    P,
    V,
    TH,
    exp_so3,
    log_so3,
    right_jacobian,
    synthetic,
)


@unittest.skipUnless(
    all(importlib.util.find_spec(m) for m in ("numpy", "scipy")), "Optional NumPy/SciPy required"
)
class ESKFTest(unittest.TestCase):
    def make(self, noise=(0, 0, 0, 0)):
        import numpy as np

        return ESKF(
            p=np.zeros(3),
            v=np.zeros(3),
            r=np.eye(3),
            ba=np.zeros(3),
            bg=np.zeros(3),
            cov=np.eye(15) * 0.01,
            gravity=[0, 0, -9.81],
            noise_density=noise,
        )

    def test_stationary_and_known_rotation_nominal(self):
        import numpy as np

        filter = self.make()
        for _ in range(10):
            filter.propagate(0.01, [0, 0, 9.81], [0, 0, 1.0])
        np.testing.assert_allclose(filter.p, 0, atol=1e-12)
        np.testing.assert_allclose(filter.v, 0, atol=1e-12)
        np.testing.assert_allclose(log_so3(filter.r), [0, 0, 0.1], atol=1e-12)
        self.assertGreater(np.linalg.eigvalsh(filter.cov).min(), 0)
        before = filter.cov.copy()
        with self.assertRaisesRegex(ValueError, "discontinuous"):
            filter.propagate(0.2, [0, 0, 9.81], [0, 0, 0])
        np.testing.assert_array_equal(filter.cov, before)

    def test_integrated_white_acceleration_process_covariance(self):
        import numpy as np

        clean = self.make()
        noisy = self.make(noise=(0.2, 0, 0, 0))
        dt = 0.02
        for f in (clean, noisy):
            f.propagate(dt, [0, 0, 9.81], [0, 0, 0])
        delta = noisy.cov - clean.cov
        np.testing.assert_allclose(delta[P, P], np.eye(3) * 0.2**2 * dt**3 / 3, atol=1e-12)
        np.testing.assert_allclose(delta[P, V], np.eye(3) * 0.2**2 * dt**2 / 2, atol=1e-12)
        np.testing.assert_allclose(delta[V, V], np.eye(3) * 0.2**2 * dt, atol=1e-12)

    def test_error_reset_jacobian_matches_finite_difference(self):
        import numpy as np

        delta = np.array([0.3, -0.25, 0.1])
        numerical = np.empty((3, 3))
        eps = 1e-7
        for i in range(3):
            step = np.eye(3)[i] * eps
            numerical[:, i] = log_so3(exp_so3(-delta) @ exp_so3(delta + step)) / eps
        np.testing.assert_allclose(right_jacobian(delta), numerical, atol=1e-8)

    def test_independent_update_joseph_and_outlier(self):
        import numpy as np

        f = self.make()
        out = f.independent_pose_update([0.1, 0, 0], exp_so3([0, 0, 0.08]), np.eye(6) * 0.01)
        self.assertTrue(out["accepted"])
        np.testing.assert_allclose(f.p, [0.05, 0, 0])
        np.testing.assert_allclose(log_so3(f.r), [0, 0, 0.04], atol=1e-12)
        np.testing.assert_allclose(f.cov[P, P], np.eye(3) * 0.005)
        self.assertGreater(np.linalg.eigvalsh(f.cov).min(), 0)
        before = [f.p.copy(), f.r.copy(), f.cov.copy()]
        result = f.independent_pose_update([5, 2, -3], np.eye(3), np.eye(6) * 0.01)
        self.assertFalse(result["accepted"])
        for a, b in zip(before, [f.p, f.r, f.cov]):
            np.testing.assert_array_equal(a, b)

    def test_position_only_baseline_has_no_inertial_input(self):
        import numpy as np

        cv = PositionCV([0, 0, 0], [1, 0, 0], np.eye(6) * 0.01)
        cv.propagate(0.1)
        np.testing.assert_allclose(cv.state[:3], [0.1, 0, 0])
        self.assertTrue(cv.update([0.11, 0, 0], np.eye(3) * 0.01))
        self.assertGreater(cv.state[0], 0.1)
        before = cv.state.copy()
        self.assertFalse(cv.update([10, 0, 0], np.eye(3) * 0.01))
        np.testing.assert_array_equal(cv.state, before)

    def test_synthetic_independent_measurements_and_pose_gap(self):
        result = synthetic(seed=20261230, seconds=8)["results"]
        f, i = result["filtered"], result["inertial"]
        self.assertTrue(f["gross_outlier_rejected"])
        self.assertGreater(f["accepted_pose_updates"], 40)
        self.assertLess(f["ate_rmse_m"], 0.2)
        self.assertLess(f["ate_rmse_m"], i["ate_rmse_m"])
        self.assertLess(f["rotation_rmse_deg"], i["rotation_rmse_deg"])
        self.assertLess(f["same_time_inlier_filtered_rmse_m"], f["same_time_inlier_raw_rmse_m"])
        self.assertTrue(result["position_only"]["gross_outlier_rejected"])
        self.assertIsNone(result["position_only"]["rotation_rmse_deg"])


if __name__ == "__main__":
    unittest.main()
