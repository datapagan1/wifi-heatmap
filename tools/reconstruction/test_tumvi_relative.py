import importlib.util
import unittest

from tools.reconstruction.tumvi_relative import (
    chi_square_description,
    initialize,
    interval_samples,
    pose_consistency,
    predict,
    score,
)

EPOCH = 1520530313199730433


@unittest.skipUnless(
    importlib.util.find_spec("numpy") and importlib.util.find_spec("scipy"), "Requires numpy/scipy"
)
class TumviRelativeTest(unittest.TestCase):
    def initial(self):
        import numpy as np

        return dict(
            p=[0, 0, 0],
            v=[1, 0, 0],
            r=np.eye(3),
            ba=np.zeros(3),
            bg=np.zeros(3),
            cov=np.eye(15) * 0.01,
            gravity=[0, 0, -9.81],
            noise_density=[0.0028, 0.00016, 0.00086, 0.000022],
        )

    def test_epoch_timestamp_interpolation_and_gap(self):
        import numpy as np

        times = EPOCH + np.array([0, 10_000_000, 20_000_000], dtype=np.int64)
        values = np.zeros((3, 6))
        values[:, 3] = [0, 1, 2]
        intervals = list(interval_samples(times, values, EPOCH + 1, EPOCH + 15_000_001))
        self.assertAlmostEqual(sum(x[0] for x in intervals), 0.015, places=12)
        self.assertAlmostEqual(intervals[0][1][0], 0.50000005, places=12)
        self.assertAlmostEqual(intervals[1][1][0], 1.25000005, places=12)
        with self.assertRaises(ValueError):
            list(interval_samples(times, values, EPOCH - 1, EPOCH + 15_000_001))
        with self.assertRaises(ValueError):
            list(
                interval_samples(
                    times + np.array([0, 0, 50_000_000]), values, EPOCH, EPOCH + 60_000_000
                )
            )

    def test_all_methods_share_initial_pose_and_missing_edge_is_not_reused(self):
        import numpy as np

        times = EPOCH + np.arange(101, dtype=np.int64) * 10_000_000
        imu = np.zeros((len(times), 6))
        imu[:, 5] = 9.81
        edge = np.eye(4)
        edge[:3, 3] = [-0.25, 0, 0]
        camera_times = [int(x) for x in times[::25]]
        edges = [
            dict(
                previous_ns=a,
                current_ns=b,
                transform_current_from_previous=edge.tolist() if i != 1 else None,
            )
            for i, (a, b) in enumerate(zip(camera_times, camera_times[1:]))
        ]
        estimate = dict(
            schema_version=1,
            coordinate_frame="left camera",
            timestamps_ns=camera_times,
            camera_to_imu=np.eye(4).tolist(),
            edges=edges,
        )
        predictions, counts = predict(estimate, times, imu, self.initial())
        for name, trajectory in predictions.items():
            np.testing.assert_array_equal(trajectory[0], np.eye(4))
            if name != "camera_chain":
                np.testing.assert_allclose(trajectory[-1][:3, 3], [1, 0, 0], atol=1e-10)
            else:
                self.assertIsNone(trajectory[-1])
        for counter in counts.values():
            self.assertEqual(
                (counter["accepted"], counter["missing"], counter["rejected"]), (3, 1, 0)
            )
        mocap = np.zeros((len(times), 7))
        mocap[:, 0] = (times - EPOCH) / 1e9
        mocap[:, 3] = 1
        scored = score(camera_times, predictions, times, mocap)
        self.assertEqual(scored["camera_chain"]["scored"], 1)
        self.assertIsNone(scored["camera_chain"]["endpoint_error_m"])
        self.assertLess(scored["relative_x1"]["ate_rmse_m"], 1e-10)
        edges[0]["current_ns"] += 1
        with self.assertRaises(ValueError):
            predict(estimate, times, imu, self.initial())

    def test_both_disjoint_pair_parities_keep_timeline_and_real_missing_edges(self):
        import numpy as np

        times = EPOCH + np.arange(101, dtype=np.int64) * 10_000_000
        imu = np.zeros((len(times), 6))
        imu[:, 5] = 9.81
        edge = np.eye(4)
        edge[:3, 3] = [-0.25, 0, 0]
        stamps = [int(x) for x in times[::25]]
        edges = [
            dict(
                previous_ns=a,
                current_ns=b,
                transform_current_from_previous=edge.tolist() if i != 1 else None,
            )
            for i, (a, b) in enumerate(zip(stamps, stamps[1:]))
        ]
        estimate = dict(
            schema_version=1,
            coordinate_frame="left camera",
            timestamps_ns=stamps,
            camera_to_imu=np.eye(4).tolist(),
            edges=edges,
        )
        for parity, expected in ((0, 2), (1, 1)):
            prediction, counts = predict(estimate, times, imu, self.initial(), pair_parity=parity)
            for name in counts:
                self.assertEqual(len(prediction[name]), len(stamps))
                self.assertEqual(counts[name]["accepted"], expected)
                self.assertEqual(counts[name]["missing"], 4 - expected)
                self.assertEqual(counts[name]["rejected"], 0)
                np.testing.assert_allclose(prediction[name][-1][:3, 3], [1, 0, 0], atol=1e-10)
            self.assertEqual(
                sum(e["transform_current_from_previous"] is not None for e in edges), 3
            )
        with self.assertRaises(ValueError):
            predict(estimate, times, imu, self.initial(), pair_parity=2)

    def test_pose_consistency_uses_cross_covariance_and_local_rotation(self):
        import numpy as np

        from tools.reconstruction.eskf import exp_so3

        stamps = [EPOCH, EPOCH + 10_000_000]
        mocap = np.zeros((2, 7))
        mocap[:, 3] = 1
        mocap[1, 0] = 0.1
        pose = np.eye(4)
        pose[:3, :3] = exp_so3([0.0, 0.0, -0.2])
        cov = np.eye(6)
        cov[0, 5] = cov[5, 0] = 0.5
        result = pose_consistency(
            stamps,
            {"f": [np.eye(4), pose]},
            {"f": [np.eye(6), cov]},
            {"f": {"nis": []}},
            np.array(stamps, dtype=np.int64),
            mocap,
        )["f"]
        self.assertAlmostEqual(result["pose_nees"]["mean"], 0.04)
        self.assertAlmostEqual(result["position_nees"]["mean"], 0.01)
        self.assertAlmostEqual(result["rotation_nees"]["mean"], 0.04)
        self.assertEqual(result["pose_nees"]["n"], 1)
        self.assertIsNone(result["nis_agreement"]["mean"])
        self.assertEqual(chi_square_description([0.0, 20.0], 6)["above99"], 1)

    def test_optional_covariance_history_includes_missing_edges_and_is_read_only(self):
        import numpy as np

        times = EPOCH + np.arange(51, dtype=np.int64) * 10_000_000
        imu = np.zeros((len(times), 6))
        imu[:, 5] = 9.81
        edge = np.eye(4)
        edge[:3, 3] = [-0.25, 0, 0]
        stamps = [int(x) for x in times[::25]]
        estimate = dict(
            schema_version=1,
            coordinate_frame="left camera",
            timestamps_ns=stamps,
            camera_to_imu=np.eye(4).tolist(),
            edges=[
                dict(
                    previous_ns=a,
                    current_ns=b,
                    transform_current_from_previous=edge.tolist() if i == 0 else None,
                )
                for i, (a, b) in enumerate(zip(stamps, stamps[1:]))
            ],
        )
        expected, expected_counts = predict(estimate, times, imu, self.initial())
        histories = {}
        events = {}
        actual, counts = predict(
            estimate, times, imu, self.initial(), pose_covariances=histories, update_events=events
        )
        self.assertEqual(events, {name: ["accepted", "missing"] for name in counts})
        self.assertEqual(counts, expected_counts)
        for name in actual:
            for a, b in zip(actual[name], expected[name], strict=True):
                if a is None:
                    self.assertIsNone(b)
                else:
                    np.testing.assert_array_equal(a, b)
        for name, history in histories.items():
            self.assertEqual(len(history), len(stamps))
            self.assertEqual(counts[name]["missing"], 1)
            np.testing.assert_array_equal(history[0], np.eye(6) * 0.01)
            self.assertFalse(np.shares_memory(history[0], history[1]))
            self.assertTrue(all(np.all(np.linalg.eigvalsh(c) > 0) for c in history))

    def test_initialization_rejects_future_mocap(self):
        import numpy as np

        times = EPOCH + np.arange(500, dtype=np.int64) * 10_000_000
        imu = np.zeros((len(times), 6))
        imu[:, 5] = 9.81
        mocap = np.zeros((len(times), 7))
        mocap[:, 3] = 1
        first = int(times[-2])
        with self.assertRaises(ValueError):
            initialize(times, imu, times, mocap, first)
        initialized = initialize(times, imu, times[:-1], mocap[:-1], first)
        np.testing.assert_allclose(initialized["gravity"], [0, 0, -9.81], atol=1e-10)
        np.testing.assert_allclose(initialized["p"], [0, 0, 0])


if __name__ == "__main__":
    unittest.main()
