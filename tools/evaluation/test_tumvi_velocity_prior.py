import unittest
from importlib.util import find_spec

from tools.evaluation.tumvi_velocity_prior import velocity_from_edges


@unittest.skipUnless(find_spec("numpy") and find_spec("scipy"), "Need NumPy and SciPy")
class TumviVelocityPriorTest(unittest.TestCase):
    def edges(self, matrices):
        times = [1_000_000_000 + i * 250_000_000 for i in range(len(matrices) + 1)]
        return times, [
            dict(previous_ns=times[i], current_ns=times[i + 1], transform_current_from_previous=m)
            for i, m in enumerate(matrices)
        ]

    def test_constant_metric_velocity_sign(self):
        import numpy as np

        edge = np.eye(4)
        edge[0, 3] = -0.5
        times, edges = self.edges([edge.tolist()] * 4)
        result = velocity_from_edges(times, edges, np.eye(4), 4, 1_000_000_000)
        np.testing.assert_allclose(result["velocity_final_imu_m_s"], [2, 0, 0], atol=1e-10)

    def test_camera_lever_arm_does_not_invent_imu_translation(self):
        import numpy as np
        from scipy.spatial.transform import Rotation

        camera_to_imu = np.eye(4)
        camera_to_imu[0, 3] = 0.1
        imu_edge = np.eye(4)
        imu_edge[:3, :3] = Rotation.from_euler("z", 10, degrees=True).as_matrix()
        edge = np.linalg.inv(camera_to_imu) @ imu_edge @ camera_to_imu
        times, edges = self.edges([edge.tolist()] * 4)
        result = velocity_from_edges(times, edges, camera_to_imu, 4, 1_000_000_000)
        np.testing.assert_allclose(result["velocity_final_imu_m_s"], [0, 0, 0], atol=1e-10)

    def test_missing_edge_refuses_and_future_edge_not_used(self):
        import numpy as np

        times, edges = self.edges([np.eye(4).tolist(), np.eye(4).tolist(), None])
        result = velocity_from_edges(times, edges, np.eye(4), 2, 500_000_000)
        self.assertEqual(result["status"], "predicted")
        with self.assertRaisesRegex(ValueError, "missing_stereo_edge"):
            velocity_from_edges(times, edges, np.eye(4), 3, 500_000_000)
