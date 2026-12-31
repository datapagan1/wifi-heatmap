import importlib.util
import unittest

from tools.reconstruction.loop_yaw import smooth_loop_yaw


@unittest.skipUnless(importlib.util.find_spec("numpy"), "Requires numpy")
class LoopYawTest(unittest.TestCase):
    def test_dense_information_and_wrap(self):
        import numpy as np

        positions = np.array([[2, 1, 3], [3, 1.1, 3], [3, 1.2, 4], [2, 1.3, 4]])
        yaw = np.deg2rad([175, -170, -120, -150])
        q = np.array([0.01, 0.02, 0.04])
        observation, r = np.deg2rad(22), 0.003
        result = smooth_loop_yaw(positions, yaw, q, observation, r)
        # 175 to -150 is +35 degrees modulo one turn; observed +22.
        innovation = np.deg2rad(-13)
        self.assertAlmostEqual(result["endpoint_innovation_rad"], innovation)
        d = np.eye(3) - np.eye(3, k=-1)
        end = np.eye(3)[-1:]
        precision = d.T @ np.diag(1 / q) @ d + end.T @ end / r
        np.testing.assert_allclose(
            result["correction_rad"][1:], np.linalg.solve(precision, end.ravel() * innovation / r)
        )
        np.testing.assert_allclose(
            result["correction_variance_rad2"][1:], np.diag(np.linalg.inv(precision))
        )
        np.testing.assert_array_equal(result["positions_m"][0], positions[0])
        np.testing.assert_allclose(
            np.diff(result["positions_m"], axis=0)[:, 1], np.diff(positions[:, 1])
        )
        np.testing.assert_allclose(
            np.linalg.norm(np.diff(result["positions_m"], axis=0), axis=1),
            np.linalg.norm(np.diff(positions, axis=0), axis=1),
        )
        self.assertEqual(result["yaw_rad"][0], yaw[0])

    def test_reintegrate_from_estimated_steps(self):
        import numpy as np

        # Exact two unit forward motions. Simulate +0.2 rad linearly growing heading
        # drift, then create the *estimated* step from a camera-local -Z motion.
        yaw = np.array([0.0, 0.1, 0.2])
        mid = np.array([0.05, 0.15])
        raw = np.vstack(
            (
                [0, 0, 0],
                np.cumsum(np.column_stack((np.sin(mid), np.zeros(2), -np.cos(mid))), axis=0),
            )
        )
        result = smooth_loop_yaw(raw, yaw, [0.01, 0.01], 0.0, 1e-8)
        np.testing.assert_allclose(
            result["positions_m"], [[0, 0, 0], [0, 0, -1], [0, 0, -2]], atol=2e-7
        )
        np.testing.assert_allclose(result["yaw_rad"], 0, atol=2e-7)
        # An erroneous heading measurement can bend even a correct route.
        exact = np.array([[0, 0, 0], [0, 0, -1], [0, 0, -2]])
        wrong = smooth_loop_yaw(exact, np.zeros(3), [0.01, 0.01], 0.2, 0.001)
        self.assertGreater(abs(wrong["positions_m"][-1, 0]), 0.1)

    def test_no_innovation_and_numeric_validation(self):
        import numpy as np

        positions = [[0, 0, 0], [0, 0, -1]]
        valid = [positions, [0, 0.5], [0.01], 0.5, 0.01]
        result = smooth_loop_yaw(*valid)
        np.testing.assert_array_equal(result["positions_m"], positions)
        np.testing.assert_array_equal(result["yaw_rad"], valid[1])
        for index, value in (
            (0, [[0, 0, 0]]),
            (0, [[0, 0, 0], [0, np.nan, 1]]),
            (1, [0]),
            (2, [0]),
            (2, [1, 1]),
            (3, [0.5]),
            (3, np.inf),
            (4, 0),
            (4, [0.01]),
            (4, np.nan),
        ):
            args = valid.copy()
            args[index] = value
            with self.subTest(index=index, value=value), self.assertRaises(ValueError):
                smooth_loop_yaw(*args)
        with self.assertRaisesRegex(ValueError, "half-turn"):
            smooth_loop_yaw(positions, [0, 0], [1], np.pi, 1)
        with self.assertRaisesRegex(ValueError, "overflow"):
            smooth_loop_yaw(positions, [0, 0], [1e308], 0.5, 1e308)
