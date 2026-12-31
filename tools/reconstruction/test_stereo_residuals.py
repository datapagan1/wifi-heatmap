import importlib.util
import unittest

from tools.reconstruction.stereo_residuals import describe, residuals


@unittest.skipUnless(
    importlib.util.find_spec("numpy") and importlib.util.find_spec("scipy"), "Requires numpy/scipy"
)
class StereoResidualsTest(unittest.TestCase):
    def test_exact_lags_with_missing_edge(self):
        import numpy as np

        result = describe(
            {
                0: np.array([1.0, 0, 0]),
                1: np.array([-1.0, 0, 0]),
                3: np.array([1.0, 0, 0]),
                4: np.array([-1.0, 0, 0]),
            }
        )
        self.assertEqual(result["count"], 4)
        self.assertEqual(result["rms_vector"], 1.0)
        self.assertEqual(result["lag"]["1"], dict(pairs=2, vector_correlation=-1.0))
        self.assertEqual(result["lag"]["2"], dict(pairs=1, vector_correlation=-1.0))
        self.assertEqual(result["lag"]["3"], dict(pairs=2, vector_correlation=1.0))
        self.assertIsNone(describe({})["lag"]["1"]["vector_correlation"])
        self.assertIsNone(
            describe({0: np.zeros(3), 1: np.zeros(3)})["lag"]["1"]["vector_correlation"]
        )

    def test_native_and_world_frames_use_correct_previous_and_current_orientation(self):
        import numpy as np
        from scipy.spatial.transform import Rotation

        from tools.reconstruction.eskf import exp_so3

        stamps = [1520530313199730433 + i * 10_000_000 for i in range(3)]
        rotation = Rotation.from_rotvec([[0, 0, 0], [0, 0, np.pi / 2], [0, 0, np.pi]])
        pose = np.zeros((3, 7))
        pose[:, 3:7] = rotation.as_quat()[:, [3, 0, 1, 2]]
        expected = np.eye(4)
        expected[:3, :3] = rotation.as_matrix()[1].T @ rotation.as_matrix()[0]
        observed = expected.copy()
        observed[:3, 3] = [1, 0, 0]
        observed[:3, :3] = expected[:3, :3] @ exp_so3([0.1, 0, 0])
        estimate = dict(
            schema_version=1,
            coordinate_frame="left camera",
            timestamps_ns=stamps,
            camera_to_imu=np.eye(4).tolist(),
            edges=[
                dict(
                    previous_ns=stamps[0],
                    current_ns=stamps[1],
                    transform_current_from_previous=observed.tolist(),
                ),
                dict(
                    previous_ns=stamps[1],
                    current_ns=stamps[2],
                    transform_current_from_previous=None,
                ),
            ],
        )
        result = residuals(estimate, np.array(stamps, dtype=np.int64), pose)
        self.assertEqual(result["valid_edge_indices"], [0])
        np.testing.assert_allclose(result["translation_native_m"]["mean_components"], [1, 0, 0])
        np.testing.assert_allclose(
            result["translation_world_m"]["mean_components"], [0, 1, 0], atol=1e-12
        )
        np.testing.assert_allclose(
            result["rotation_native_rad"]["mean_components"], [0.1, 0, 0], atol=1e-12
        )
        np.testing.assert_allclose(
            result["rotation_world_rad"]["mean_components"], [0.1, 0, 0], atol=1e-12
        )
        self.assertIsNone(result["translation_world_m"]["lag"]["1"]["vector_correlation"])
        estimate["edges"][1]["previous_ns"] += 1
        with self.assertRaises(ValueError):
            residuals(estimate, np.array(stamps, dtype=np.int64), pose)


if __name__ == "__main__":
    unittest.main()
