import importlib.util
import unittest


@unittest.skipUnless(importlib.util.find_spec("numpy"), "Requires numpy")
class LoopSuiteTest(unittest.TestCase):
    def test_injections_and_position_only_correction(self):
        import numpy as np

        from tools.evaluation.fixture import pose
        from tools.evaluation.loop_suite import correct, inject

        frames = [dict(position_xyz_m=[x, 1, 0], yaw_deg=90, pitch_deg=0) for x in (0, 1, 2, 1, 0)]
        truth, _ = inject(frames, "truth")
        step, yaw = inject(frames, "step")
        np.testing.assert_allclose(
            step - truth, [[0, 0, 0], [0, 0, 0], [0.5, 0, 0], [0.5, 0, 0], [0.5, 0, 0]]
        )
        np.testing.assert_array_equal(yaw, 0)
        linear, yaw = inject(frames, "linear")
        nonlinear, nyaw = inject(frames, "nonlinear")
        np.testing.assert_allclose(nonlinear[[0, -1]], linear[[0, -1]], atol=1e-14)
        np.testing.assert_array_equal(yaw, nyaw)
        bent, yaw = inject(frames, "heading")
        np.testing.assert_allclose(np.linalg.norm(np.diff(bent, axis=0), axis=1), 1)
        self.assertAlmostEqual(yaw[-1], 6)
        self.assertNotEqual(bent[-1, 2], 0)
        # Rotating a forward unit vector by positive fixture yaw goes toward +X.
        self.assertGreater(pose([0, 0, 0], 6)[0][2][0], 0)
        hard = correct(linear, np.zeros(3), "hard")
        soft = correct(linear, np.zeros(3), "soft")
        np.testing.assert_allclose(hard[-1], truth[0])
        np.testing.assert_allclose(soft[-1] - truth[0], np.array([0.4, 0, -0.3]) * 0.01 / 0.26)
        np.testing.assert_array_equal(correct(truth, np.zeros(3), "raw"), truth)
