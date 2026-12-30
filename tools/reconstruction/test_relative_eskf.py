import importlib.util
import unittest

from tools.reconstruction.eskf import ESKF, exp_so3, log_so3
from tools.reconstruction.relative_eskf import (
    RelativeESKF,
    camera_edge_to_imu,
    relative_prediction,
)


@unittest.skipUnless(
    importlib.util.find_spec("numpy") and importlib.util.find_spec("scipy"), "Requires numpy/scipy"
)
class RelativeEskfTest(unittest.TestCase):
    def model(self, position_sigma=0.1):
        import numpy as np

        return ESKF(
            p=[2, 1, 0],
            v=[0.6, 0, 0],
            r=np.eye(3),
            ba=np.zeros(3),
            bg=np.zeros(3),
            cov=np.diag(np.repeat([position_sigma, 0.1, 0.02, 0.1, 0.01], 3) ** 2),
            gravity=[0, 0, -9.81],
            noise_density=[0.0028, 0.00016, 0.00086, 0.000022],
        )

    def test_jacobian_matches_right_tangent_finite_difference(self):
        import numpy as np

        p = np.array([4.1, -2.3, 0.6])
        previous_p = np.array([3.9, -2.4, 0.9])
        r, previous_r = exp_so3([0.3, 0.1, -0.5]), exp_so3([0.1, -0.3, -0.2])
        t, orientation, h = relative_prediction(p, r, previous_p, previous_r)
        eps = 1e-6
        for col in range(21):
            d = np.eye(21)[col] * eps
            dt, dr, _ = relative_prediction(
                p + d[:3],
                r @ exp_so3(d[6:9]),
                previous_p + d[15:18],
                previous_r @ exp_so3(d[18:21]),
            )
            numeric = np.r_[(dt - t) / eps, log_so3(orientation.T @ dr) / eps]
            np.testing.assert_allclose(numeric, h[:, col], atol=1e-6)

    def test_camera_lever_arm_covariance(self):
        import numpy as np

        transform = np.eye(4)
        transform[:3, :3] = exp_so3([0.2, -0.1, 0.3])
        transform[:3, 3] = [0.07, 0.04, -0.02]
        edge = np.eye(4)
        edge[:3, :3] = exp_so3([0.04, 0.08, -0.02])
        edge[:3, 3] = [0.03, -0.01, 0.2]
        cov = np.diag([0.01, 0.02, 0.03, 0.004, 0.005, 0.006]) ** 2
        expected, transferred = camera_edge_to_imu(edge, transform, cov)
        j = np.zeros((6, 6))
        eps = 1e-6
        for i in range(6):
            d = np.eye(6)[i] * eps
            changed = edge.copy()
            changed[:3, 3] += d[:3]
            changed[:3, :3] = edge[:3, :3] @ exp_so3(d[3:])
            actual = transform @ changed @ np.linalg.inv(transform)
            j[:, i] = np.r_[
                (actual[:3, 3] - expected[:3, 3]) / eps,
                log_so3(expected[:3, :3].T @ actual[:3, :3]) / eps,
            ]
        np.testing.assert_allclose(transferred, j @ cov @ j.T, atol=1e-10)

    def test_exact_clone_does_not_invent_absolute_information(self):
        import numpy as np

        m = self.model()
        before = m.cov.copy()
        relative = RelativeESKF(m)
        self.assertTrue(relative.update(np.eye(4), np.eye(6) * 0.001)["accepted"])
        np.testing.assert_allclose(m.cov, before, atol=1e-12)
        np.testing.assert_allclose(m.p, [2, 1, 0])

    def test_position_gauge_unobservable_after_interval(self):
        import numpy as np

        models = [self.model(0.1), self.model(10)]
        filters = [RelativeESKF(m) for m in models]
        for f in filters:
            for _ in range(25):
                f.propagate(0.01, [0, 0, 9.81], [0, 0, 0])
            edge = np.eye(4)
            edge[:3, 3] = [-0.13, 0, 0]
            self.assertTrue(f.update(edge, np.eye(6) * 0.0001)["accepted"])
        np.testing.assert_allclose(models[0].p, models[1].p, atol=1e-10)
        np.testing.assert_allclose(
            models[1].cov[:3, :3] - models[0].cov[:3, :3], np.eye(3) * 99.99, atol=1e-9
        )

    def test_rejected_edge_retires_clone_without_altering_state(self):
        import numpy as np

        f = RelativeESKF(self.model())
        f.propagate(0.02, [0, 0, 9.81], [0, 0, 0])
        before, p = f.model.cov.copy(), f.model.p.copy()
        edge = np.eye(4)
        edge[:3, 3] = [100, 0, 0]
        self.assertFalse(f.update(edge, np.eye(6) * 1e-4)["accepted"])
        np.testing.assert_array_equal(f.model.cov, before)
        np.testing.assert_array_equal(f.previous_p, p)
        self.assertTrue(f.update(np.eye(4), np.eye(6) * 1e-4)["accepted"])


if __name__ == "__main__":
    unittest.main()
