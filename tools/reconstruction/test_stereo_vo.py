import importlib.util
import tempfile
import unittest
from pathlib import Path

from tools.reconstruction.stereo_vo import (
    camera_index,
    epipolar_candidates,
    estimate_edges,
    monocular_relative,
    mutual_ratio,
    project,
    relative_pose,
    score,
    selected_timestamps,
    triangulate,
)


@unittest.skipUnless(importlib.util.find_spec("numpy"), "optional stereo dependencies")
class StereoIndexTest(unittest.TestCase):
    def test_exact_native_timestamp_pairing(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "data.csv"
            ts = 1_520_530_320_000_000_001
            times = [ts + i * 50_000_000 for i in range(400)]
            path.write_text("#timestamp [ns],filename\n" + "\n".join(f"{t},{t}.png" for t in times))
            index = camera_index(path)
            selected = selected_timestamps(index, index)
            self.assertEqual(selected[0], ts + 5_000_000_000)
            self.assertEqual(selected[-1], ts + 17_000_000_000)
            self.assertEqual(len(selected), 49)
            with self.assertRaisesRegex(ValueError, "timestamps differ"):
                selected_timestamps(index, {t: f"{t}.png" for t in times[1:]})
            path.write_text("#timestamp [ns],filename\n" + f"{ts},../escape.png\n")
            with self.assertRaisesRegex(ValueError, "timestamp or filename"):
                camera_index(path)

    def test_explicit_window_and_no_truncation(self):
        ts = 1_520_530_320_000_000_001
        times = [ts + i * 50_000_000 for i in range(1201)]
        index = {t: f"{t}.png" for t in times}
        selected = selected_timestamps(index, index, start_seconds=25, duration_seconds=30)
        self.assertEqual(len(selected), 121)
        self.assertEqual(selected[0], ts + 25_000_000_000)
        self.assertEqual(selected[-1], ts + 55_000_000_000)
        self.assertEqual(
            selected_timestamps(index, index),
            selected_timestamps(index, index, start_seconds=5, duration_seconds=12),
        )
        for start, duration in ((-1, 12), (True, 12), (5, 0), (5, -1), (5.5, 12), (25, 30.5)):
            with self.subTest(start=start, duration=duration), self.assertRaises(ValueError):
                selected_timestamps(index, index, start_seconds=start, duration_seconds=duration)
        for start, duration in ((35, 30), (10**20, 1)):
            with self.assertRaisesRegex(ValueError, "Incomplete"):
                selected_timestamps(index, index, start_seconds=start, duration_seconds=duration)
        missing = dict(index)
        del missing[ts + 40_000_000_000]
        with self.assertRaisesRegex(ValueError, "Discontinuous"):
            selected_timestamps(missing, missing, start_seconds=25, duration_seconds=30)


@unittest.skipUnless(
    all(importlib.util.find_spec(x) for x in ("numpy", "scipy", "cv2")),
    "optional stereo dependencies",
)
class StereoGeometryTest(unittest.TestCase):
    def test_metric_triangulation_and_robust_relative_pose(self):
        import cv2
        import numpy as np
        from scipy.spatial.transform import Rotation

        rng = np.random.default_rng(42)
        cv2.setRNGSeed(42)
        k = np.array([[190.0, 0, 255.5], [0, 190.0, 255.5], [0, 0, 1.0]])
        t = np.eye(4)
        t[:3, 3] = [-0.1, 0.001, 0]
        t[:3, :3] = Rotation.from_rotvec([0.01, -0.02, 0]).as_matrix()
        points = np.column_stack(
            (rng.uniform(-1, 1, 80), rng.uniform(-1, 1, 80), rng.uniform(1, 3, 80))
        )
        right = points @ t[:3, :3].T + t[:3, 3]
        recovered, valid = triangulate(project(points, k), project(right, k), k, t)
        self.assertTrue(valid.all())
        np.testing.assert_allclose(recovered, points, atol=1e-8)
        bad = np.array([[0.0, 0.0, 20.0]])
        _, mask = triangulate(project(bad, k), project(bad @ t[:3, :3].T + t[:3, 3], k), k, t)
        self.assertFalse(mask[0])
        rot = Rotation.from_rotvec([0.02, 0.08, -0.03]).as_matrix()
        trans = np.array([0.12, -0.02, 0.04])
        pixels = project(points @ rot.T + trans, k)
        pixels[:12] += rng.uniform(20, 50, (12, 2))
        pred, details = relative_pose(points, pixels, k)
        self.assertGreaterEqual(details["inliers"], 68)
        np.testing.assert_allclose(pred[:3, :3], rot, atol=1e-5)
        np.testing.assert_allclose(pred[:3, 3], trans, atol=1e-5)
        self.assertIsNone(relative_pose(points[:10], pixels[:10], k)[0])

    def test_monocular_returns_rotation_and_direction_not_scale(self):
        import cv2
        import numpy as np
        from scipy.spatial.transform import Rotation

        rng = np.random.default_rng(42)
        cv2.setRNGSeed(42)
        p = np.column_stack(
            (rng.uniform(-1, 1, 100), rng.uniform(-1, 1, 100), rng.uniform(1, 3, 100))
        )
        k = np.array([[190.0, 0, 255.5], [0, 190.0, 255.5], [0, 0, 1.0]])
        r = Rotation.from_rotvec([0.02, 0.08, -0.03]).as_matrix()
        t = np.array([0.3, -0.02, 0.04])
        q = p @ r.T + t
        model, details = monocular_relative(project(p, k), project(q, k), k)
        self.assertGreaterEqual(details["inliers"], 90)
        np.testing.assert_allclose(model[:3, :3], r, atol=1e-6)
        np.testing.assert_allclose(model[:3, 3], t / np.linalg.norm(t), atol=1e-6)
        self.assertIsNone(monocular_relative(project(p[:10], k), project(q[:10], k), k)[0])

    def test_guided_stereo_excludes_impossible_descriptor_distractors(self):
        import numpy as np

        k = np.array([[190.0, 0, 255.5], [0, 190.0, 255.5], [0, 0, 1.0]])
        t = np.eye(4)
        t[0, 3] = -0.1
        left = np.array([[200.0, 100.0], [230.0, 100.0], [260.0, 100.0]])
        right = np.array([[190.0, 100.0], [220.0, 100.0], [250.0, 100.0], [190.0, 110.0]])
        ld = np.array([[0.0, 0.0], [10.0, 0.0], [20.0, 0.0]], dtype=np.float32)
        rd = np.array([[1.0, 0.0], [11.0, 0.0], [21.0, 0.0], [0.0, 0.0]], dtype=np.float32)
        self.assertIn((0, 3), mutual_ratio(ld, rd))
        allowed = epipolar_candidates(left, right, k, t)
        self.assertEqual(allowed[:, -1].tolist(), [0, 0, 0])
        self.assertEqual(mutual_ratio(ld, rd, allowed), [(0, 0), (1, 1), (2, 2)])
        # Exactly one eligible candidate in each direction cannot establish
        # descriptor distinctiveness. Do not silently drop the ratio test.
        left[:, 1] = [100.0, 110.0, 120.0]
        right = left.copy()
        allowed = epipolar_candidates(left, right, k, t)
        np.testing.assert_array_equal(allowed, np.eye(3, dtype=np.uint8))
        self.assertEqual(mutual_ratio(ld, rd[:3], allowed), [])

    def test_epipolar_mask_uses_full_calibrated_relative_transform(self):
        import numpy as np
        from scipy.spatial.transform import Rotation

        k = np.array([[190.0, 0, 255.5], [0, 190.0, 255.5], [0, 0, 1.0]])
        t = np.eye(4)
        t[:3, :3] = Rotation.from_rotvec([0.11, -0.07, 0.09]).as_matrix()
        t[:3, 3] = [-0.1, 0.02, 0.015]
        points = np.array([[0.3, 0.2, 1.5], [-0.3, -0.1, 2.3], [0.2, -0.4, 3.0]])
        left = project(points, k)
        right = project(points @ t[:3, :3].T + t[:3, 3], k)
        other = project(2 * points @ t[:3, :3].T + t[:3, 3], k)
        tangent = other - right
        normal = np.column_stack((-tangent[:, 1], tangent[:, 0]))
        normal /= np.linalg.norm(normal, axis=1)[:, None]
        np.testing.assert_array_equal(epipolar_candidates(left, right, k, t).diagonal(), [1, 1, 1])
        np.testing.assert_array_equal(
            epipolar_candidates(left, right + 3 * normal, k, t).diagonal(), [0, 0, 0]
        )
        with self.assertRaisesRegex(ValueError, "Degenerate"):
            epipolar_candidates(left, right, k, np.eye(4))

    def test_guided_matching_feeds_existing_metric_gates_without_changing_them(self):
        import numpy as np

        k = np.array([[190.0, 0, 255.5], [0, 190.0, 255.5], [0, 0, 1.0]])
        t = np.eye(4)
        t[0, 3] = -0.1
        left = np.array(
            [[x, y] for y in range(100, 160, 10) for x in range(180, 260, 20)], dtype=float
        )
        depth = np.linspace(1.5, 3.0, len(left))
        points = np.column_stack(((left - k[:2, 2]) * depth[:, None] / 190.0, depth))
        right = project(points + t[:3, 3], k)
        ld = np.eye(len(left), 128, dtype=np.float32) * 10
        rd = np.vstack((ld + 0.1, ld))
        wrong = right + [0.0, 5.0]
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            indices = [{1: "1.png", 2: "2.png"}] * 2
            for camera in ("cam0", "cam1"):
                folder = root / "mav0" / camera / "data"
                folder.mkdir(parents=True)
                for name in indices[0].values():
                    (folder / name).write_bytes(b"synthetic feature fixture")

            def load(path, _mapping, _sift):
                return (
                    (left, ld)
                    if path.parent.parent.name == "cam0"
                    else (np.vstack((right, wrong)), rd)
                )

            maps = [(k,), (k,)]
            base = estimate_edges(root, indices, [1, 2], maps, t, {}, load_features=load)
            guided = estimate_edges(
                root, indices, [1, 2], maps, t, {}, load_features=load, guided_stereo=True
            )
        self.assertEqual(base[0]["previous_stereo_points"], 0)
        self.assertEqual(guided[0]["previous_stereo_points"], len(left))
        np.testing.assert_allclose(
            guided[0]["transform_current_from_previous"], np.eye(4), atol=1e-5
        )

    def test_same_line_repeated_descriptors_can_create_wrong_metric_depth(self):
        import numpy as np

        k = np.array([[190.0, 0, 255.5], [0, 190.0, 255.5], [0, 0, 1.0]])
        t = np.eye(4)
        t[0, 3] = -0.1
        left = np.array([[210.0, 100.0], [250.0, 100.0], [290.0, 100.0], [330.0, 100.0]])
        right = left - [9.5, 0.0]
        # Four points at 2 m. The first two repeated patterns are confused
        # on the very same epipolar line; two off-line descriptor rivals
        # make the unrestricted ratio reject these ambiguous associations.
        ld = np.array([[0.0, 0.0], [10.0, 0.0], [20.0, 0.0], [30.0, 0.0]], dtype=np.float32)
        rd = np.array(
            [[10.1, 0.0], [0.1, 0.0], [20.1, 0.0], [30.1, 0.0], [0.11, 0.0], [10.11, 0.0]],
            dtype=np.float32,
        )
        right = np.vstack((right, right[:2] + [0.0, 10.0]))
        guided = epipolar_candidates(left, right, k, t)
        base_pairs = mutual_ratio(ld, rd)
        guided_pairs = mutual_ratio(ld, rd, guided)
        self.assertEqual(base_pairs, [(2, 2), (3, 3)])
        self.assertEqual(guided_pairs, [(0, 1), (1, 0), (2, 2), (3, 3)])

        def depths(pairs):
            i, j = np.asarray(pairs).T
            xyz, valid = triangulate(left[i], right[j], k, t)
            wrong = int(np.count_nonzero(np.abs(xyz[:, 2] - 2.0) > 0.1))
            self.assertEqual(wrong, int(np.count_nonzero(i[valid] != j[valid])))
            return len(xyz), wrong

        self.assertEqual(depths(base_pairs), (2, 0))
        # One swapped match is behind the camera and rejected; the other
        # passes every physical gate, but is a wrong depth (1/3).
        self.assertEqual(depths(guided_pairs), (3, 1))
        duplicated = rd.copy()
        duplicated[:2] = [0.0, 0.0]
        self.assertNotIn((0, 0), mutual_ratio(ld, duplicated, guided))
        self.assertNotIn((0, 1), mutual_ratio(ld, duplicated, guided))

    def test_scoring_never_chains_across_failed_edge(self):
        import numpy as np

        from tools.reconstruction.tumvi import POSE_HEADER

        origin = 1_520_530_320_000_000_001
        times = [origin + i * 100_000_000 for i in range(4)]
        cam = np.eye(4)
        cam[1, 3] = 0.1
        edge = np.eye(4)
        edge[0, 3] = -0.1
        result = dict(
            schema_version=1,
            coordinate_frame="left camera",
            timestamps_ns=times,
            camera_to_imu=cam.tolist(),
            edges=[
                dict(
                    previous_ns=a,
                    current_ns=b,
                    transform_current_from_previous=None if i == 1 else edge.tolist(),
                )
                for i, (a, b) in enumerate(zip(times, times[1:]))
            ],
        )
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "mocap.csv"
            path.write_text(
                ",".join(POSE_HEADER)
                + "\n"
                + "\n".join(f"{origin + i * 10_000_000},{i * 0.01},0,0,1,0,0,0" for i in range(31))
            )
            metrics = score(result, path)
            self.assertEqual(metrics["accepted"], 2)
            self.assertEqual(metrics["initial_aligned_contiguous_edges"], 1)
            self.assertAlmostEqual(metrics["relative_translation_m"]["rmse"], 0)
            self.assertAlmostEqual(metrics["chain_translation_m"]["rmse"], 0)


if __name__ == "__main__":
    unittest.main()
