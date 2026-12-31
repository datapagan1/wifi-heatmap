import unittest

from tools.evaluation.rgbd_dev_score import evaluate, reference_at, reference_rows


class ScoreTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import numpy as np
            from scipy.spatial.transform import Rotation
        except ImportError:
            raise unittest.SkipTest("NumPy/SciPy unavailable") from None
        cls.np, cls.rotation = np, Rotation

    def test_strict_brackets_and_exact_epoch(self):
        times, poses = reference_rows(
            b"1305031910.100000 1 2 3 0 0 0 1\n"
            b"1305031910.140000 3 2 3 0 0 1 0\n"
            b"1305031910.190000 3 2 3 0 0 1 0\n"
        )
        middle = reference_at(times, poses, times[0] + 20_000_000)
        self.np.testing.assert_allclose(middle[:3, 3], [2, 2, 3])
        self.assertAlmostEqual(
            self.rotation.from_matrix(middle[:3, :3]).magnitude(), self.np.pi / 2
        )
        self.assertIsNone(reference_at(times, poses, times[1] + 1))
        self.assertIsNone(reference_at(times, poses, times[0] - 1))
        self.assertIsNotNone(reference_at(times, poses, times[-1]))

    def test_fixed_anchor_and_missing_pose(self):
        np = self.np
        times = [1_000_000_000, 1_030_000_000, 1_060_000_000]
        angle = 0.45
        q = self.rotation.from_euler("z", angle).as_quat()
        rot = self.rotation.from_quat(q).as_matrix()
        positions = [np.array([3, 5, 7]) + rot @ np.array([x, 0, 0]) for x in (0, 0.1, 0.2)]
        truth = np.array([list(p) + list(q) for p in positions])
        a = np.eye(4)
        b = np.eye(4)
        b[0, 3] = 0.1
        c = np.eye(4)
        c[0, 3] = 0.2
        native = [
            dict(
                rgb_ns=times[0],
                camera_to_anchor=a,
                previous_paired_rgb_ns=None,
                factor="anchor",
                source_to_destination=None,
            ),
            dict(
                rgb_ns=times[1],
                camera_to_anchor=b,
                previous_paired_rgb_ns=times[0],
                factor="accepted",
                source_to_destination=np.linalg.inv(b),
            ),
            dict(
                rgb_ns=times[2],
                camera_to_anchor=c,
                previous_paired_rgb_ns=times[1],
                factor="accepted",
                source_to_destination=np.linalg.inv(c) @ b,
            ),
        ]
        keys = [native[0], dict(native[1], camera_to_anchor=None), native[2]]
        result = evaluate(native, keys, times, truth)
        self.assertEqual(result["native"]["scored"], 3)
        self.assertAlmostEqual(result["native"]["position"]["rms"], 0)
        self.assertAlmostEqual(result["relative"]["position"]["rms"], 0)
        self.assertEqual(result["keyframes"]["scored"], 2)
        self.assertEqual(result["keyframes"]["total"], 3)
        self.assertIsNone(result["keyframes"]["rows"][1]["translation_m"])
        with self.assertRaises(ValueError):
            evaluate([dict(native[0], camera_to_anchor=b), *native[1:]], keys, times, truth)

    def test_long_pair_estimated_walk_and_missing_denominator(self):
        np = self.np
        times = [1_000_000_000, 21_000_000_000, 41_000_000_000]
        truth = np.array(
            [[0, 0, 0, 0, 0, 0, 1], [1, 0, 0, 0, 0, 0, 1], [2, 0, 0, 0, 0, 0, 1]], dtype=float
        )
        poses = [np.eye(4) for _ in times]
        poses[1][0, 3] = 1.1
        poses[2][0, 3] = 2.2
        native = [
            dict(
                rgb_ns=t,
                camera_to_anchor=pose,
                factor="anchor" if i == 0 else "accepted",
                previous_paired_rgb_ns=None if i == 0 else times[i - 1],
                source_to_destination=None if i == 0 else np.linalg.inv(pose) @ poses[i - 1],
            )
            for i, (t, pose) in enumerate(zip(times, poses))
        ]
        keys = [
            dict(native[0], target_ns=times[0]),
            dict(native[1], rgb_ns=None, target_ns=times[1], camera_to_anchor=None),
            dict(native[2], target_ns=times[2]),
        ]
        result = evaluate(native, keys, times, truth)["long_pairs"]
        self.assertEqual(result["total"], 3)
        self.assertEqual(result["scored"], 1)
        self.assertAlmostEqual(result["translation_per_walk"]["median"], 0.2 / 2.2)

    def test_recognizer_direction_walk_and_true_return_group(self):
        np = self.np
        times = [1_000_000_000, 11_000_000_000, 21_000_000_000]
        truth = np.array(
            [[0, 0, 0, 0, 0, 0, 1], [1, 1, 0, 0, 0, 0, 1], [0.8, 0, 0, 0, 0, 0, 1]], dtype=float
        )
        poses = [np.eye(4) for _ in times]
        poses[1][:3, 3] = [1, 1, 0]
        poses[2][0, 3] = 0.8
        # The late camera has wrong orientation but its position in the first
        # optical frame is right. Reverse-direction translation would not be zero.
        poses[2][:3, :3] = self.rotation.from_euler("z", 20, degrees=True).as_matrix()
        native = [
            dict(
                rgb_ns=t,
                camera_to_anchor=pose,
                factor="anchor" if i == 0 else "accepted",
                previous_paired_rgb_ns=None if i == 0 else times[i - 1],
                source_to_destination=None if i == 0 else np.linalg.inv(pose) @ poses[i - 1],
            )
            for i, (t, pose) in enumerate(zip(times, poses))
        ]
        keys = [native[0], native[2]]
        result = evaluate(native, keys, times, truth)["long_pairs"]
        self.assertEqual(result["true_returns"]["total"], 1)
        self.assertEqual(result["other_reference_pairs"]["total"], 0)
        self.assertAlmostEqual(result["rows"][0]["walked_m"], 0.8)
        self.assertAlmostEqual(result["rows"][0]["translation_m"], 0)
        self.assertAlmostEqual(result["rows"][0]["rotation_deg"], 20)
