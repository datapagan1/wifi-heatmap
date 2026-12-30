from pathlib import Path
import tempfile
import json
import unittest

from tools.evaluation.fixture import write_fixture
from tools.reconstruction.tsdf import TSDF, fixture_frames, replay_frames, write_ply


IDENTITY = [[1, 0, 0, 0], [0, 1, 0, 0], [0, 0, 1, 0], [0, 0, 0, 1]]
INTRINSICS = dict(fx=4, fy=4, cx=3.5, cy=3.5)


class TSDFTest(unittest.TestCase):
    def test_plane_from_axial_depth(self):
        grid = TSDF((-0.2, -0.2, 0.5), (0.2, 0.2, 2.5), 0.1, 0.2)
        grid.integrate([2000] * 64, 8, 8, INTRINSICS, IDENTITY)
        points = list(grid.surface_points())
        self.assertEqual(len(points), 16)
        for x, y, z in points:
            self.assertAlmostEqual(z, 2)
        self.assertGreater(grid.observed_count(), len(points))
        # Voxels farther behind the plane than the truncation are unknown.
        self.assertEqual(grid.weights[-1], 0)

    def test_pose_translation(self):
        grid = TSDF((-0.2, -0.2, 1.5), (0.2, 0.2, 3.5), 0.1, 0.2)
        moved = [[1, 0, 0, 0], [0, 1, 0, 0], [0, 0, 1, -1], [0, 0, 0, 1]]
        grid.integrate([2000] * 64, 8, 8, INTRINSICS, moved)
        points = list(grid.surface_points())
        self.assertTrue(points)
        for point in points:
            self.assertAlmostEqual(point[2], 3)

    def test_unknown_and_confidence_not_invented(self):
        grid = TSDF((-0.2, -0.2, 1), (0.2, 0.2, 2.4), 0.1, 0.2)
        grid.integrate([0] * 64, 8, 8, INTRINSICS, IDENTITY)
        grid.integrate([2000] * 64, 8, 8, INTRINSICS, IDENTITY, bytes(64))
        self.assertEqual(grid.observed_count(), 0)
        self.assertEqual(list(grid.surface_points()), [])
        grid.integrate([2000] * 64, 8, 8, INTRINSICS, IDENTITY, bytes([128]) * 64)
        self.assertEqual(list(grid.surface_points(min_weight=1)), [])
        self.assertTrue(list(grid.surface_points(min_weight=0.5)))

    def test_no_interpolation_through_unobserved_voxel(self):
        grid = TSDF((0, 0, 0), (3, 1, 1), 1, 1)
        grid.sums[0], grid.sums[2] = 0.5, -0.5
        grid.weights[0], grid.weights[2] = 1, 1
        self.assertEqual(list(grid.surface_points()), [])

    def test_invalid_inputs(self):
        with self.assertRaises(ValueError):
            TSDF((0, 0, 0), (1, 1, 1), 0.2, 0.1)
        grid = TSDF((0, 0, 0), (1, 1, 1), 0.1, 0.2)
        with self.assertRaises(ValueError):
            grid.integrate([1000], 1, 1, INTRINSICS, IDENTITY, bytes(2))
        with self.assertRaises(ValueError):
            list(grid.surface_points(0))

    def test_fixture_rejects_external_payload_reference(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "fixture"
            write_fixture(path, 8, 8)
            manifest = path / "fixture.json"
            data = json.loads(manifest.read_text())
            data["frames"][0]["files"]["sparse"] = "../outside"
            manifest.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "filename"):
                list(fixture_frames(path))

    def test_fixture_default_uses_sparse_and_capture_reads_native(self):
        with tempfile.TemporaryDirectory() as temp:
            fixture = Path(temp) / "fixture"
            write_fixture(fixture, 8, 8)
            sparse, *_, confidence = next(fixture_frames(fixture))
            dense, *_, oracle_conf = next(fixture_frames(fixture, dense_oracle=True))
            self.assertNotEqual(sparse, dense)
            self.assertTrue(confidence)
            self.assertIsNone(oracle_conf)
            capture = Path(__file__).parents[1] / "fixtures" / "capture-v1"
            frames = list(replay_frames(capture, 0, "RAW"))
            self.assertEqual(len(frames), 1)
            depth, w, h, k, transform, confidence = frames[0]
            self.assertEqual(depth, (1000, 0))
            self.assertEqual((w, h), (2, 1))
            self.assertEqual(confidence, b"\xff\x00")
            self.assertEqual(transform[3], [0, 0, 0, 1])
            out = Path(temp) / "mesh.ply"
            write_ply(out, [(0, 1, 2)])
            self.assertIn("element vertex 1", out.read_text())
            with self.assertRaises(FileExistsError):
                write_ply(out, [])


if __name__ == "__main__":
    unittest.main()
