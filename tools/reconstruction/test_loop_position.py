import importlib.util
import unittest

from tools.reconstruction.loop_position import smooth_loop


@unittest.skipUnless(importlib.util.find_spec("numpy"), "Requires numpy")
class LoopPositionTest(unittest.TestCase):
    def test_batch_gaussian_factor_graph_matches_closed_form(self):
        import numpy as np

        positions = np.array([[3, 5, 1], [4, 5, 1], [4, 6, 1], [3.4, 5.2, 1.1]])
        q = np.array([[0.01, 0.02, 0.04], [0.03, 0.06, 0.02], [0.02, 0.01, 0.03]])
        observed = np.array([0.01, -0.02, 0.03])
        r = np.array([0.01, 0.03, 0.02])
        result = smooth_loop(positions, q, observed, r)
        # Independent dense information matrix, fixing the origin correction at zero.
        n = len(positions) - 1
        difference = np.eye(n) - np.eye(n, k=-1)
        endpoint = np.eye(n)[-1:]
        residual = observed - (positions[-1] - positions[0])
        for axis in range(3):
            precision = (
                difference.T @ np.diag(1 / q[:, axis]) @ difference
                + endpoint.T @ endpoint / r[axis]
            )
            expected = np.linalg.solve(precision, endpoint.ravel() * residual[axis] / r[axis])
            np.testing.assert_allclose(result["correction_m"][1:, axis], expected)
            np.testing.assert_allclose(
                result["correction_variance_m2"][1:, axis], np.diag(np.linalg.inv(precision))
            )
        np.testing.assert_array_equal(result["positions_m"][0], positions[0])
        np.testing.assert_array_equal(result["correction_variance_m2"][0], [0, 0, 0])

    def test_soft_return_reduces_linear_drift_without_forcing_endpoint(self):
        import numpy as np

        truth = np.array([[0, 0, 1], [1, 0, 1], [1, 1, 1], [0, 1, 1], [0, 0, 1]])
        raw = truth + np.linspace(0, 1, 5)[:, None] * [0.5, 0.2, 0.1]
        q = np.full((4, 3), 0.04)
        result = smooth_loop(raw, q, [0, 0, 0], [0.04] * 3)
        np.testing.assert_allclose(result["positions_m"] - truth, (raw - truth) * 0.2)
        np.testing.assert_array_equal(raw[-1], [0.5, 0.2, 1.1])
        self.assertGreater(np.linalg.norm(result["positions_m"][-1] - truth[-1]), 0)

    def test_mismarked_or_open_route_is_not_identifiable_from_endpoint(self):
        import numpy as np

        raw = np.array([[0, 0, 0], [1, 0, 0], [2, 0, 0]])
        # A false same-mark observation harms a perfectly correct open route.
        wrong = smooth_loop(raw, np.ones((2, 3)), [0, 0, 0], [0.01] * 3)
        self.assertGreater(np.linalg.norm(wrong["positions_m"][-1] - raw[-1]), 1.9)
        # A genuine independently observed nonzero endpoint displacement does not.
        right = smooth_loop(raw, np.ones((2, 3)), [2, 0, 0], [0.01] * 3)
        np.testing.assert_array_equal(right["positions_m"], raw)

    def test_rejects_bad_inputs_and_numeric_overflow(self):
        import numpy as np

        positions = [[0, 0, 0], [1, 1, 1]]
        valid = [positions, [[1, 1, 1]], [0, 0, 0], [1, 1, 1]]
        for index, value in (
            (0, [[0, 0, 0]]),
            (0, [[0, 0, 0], [1, np.nan, 1]]),
            (1, [[1, 1, 0]]),
            (2, [0, 0]),
            (3, [0, 1, 1]),
            (3, [1, np.inf, 1]),
        ):
            args = valid.copy()
            args[index] = value
            with self.subTest(index=index, value=value), self.assertRaises(ValueError):
                smooth_loop(*args)
        with self.assertRaisesRegex(ValueError, "overflow"):
            smooth_loop([[0, 0, 0], [0, 0, 0]], [[1e308] * 3], [0, 0, 0], [1e308] * 3)


if __name__ == "__main__":
    unittest.main()
