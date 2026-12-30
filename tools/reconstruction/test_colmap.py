import importlib.util
import json
import math
import tempfile
import unittest
from pathlib import Path

from tools.capture.depth_replay import pinhole_transforms
from tools.capture.reader import rotate
from tools.reconstruction.colmap import export_model, quaternion


class ModelTest(unittest.TestCase):
    def make_replay(self, root):
        replay = root / "replay"
        replay.mkdir()
        header = dict(
            type="header",
            schema_version=1,
            segment=0,
            clip_id=3,
            camera_axes="opencv_right_down_forward",
            world_axes="observed_anchor_relative_metres",
            matrix_layout="row_major_4x4",
            pixel_layout="coded RGB, not display-rotated",
        )
        entries = [header]
        half = math.sqrt(0.5)
        for i in range(3):
            c2a, a2c = pinhole_transforms((1 + i, 2, 3, 0, half, 0, half), (1, 2, 3, 0, 0, 0, 1))
            filename = f"image-{i:09d}.ppm"
            (replay / filename).write_bytes(b"P6\n4 2\n255\n" + bytes([i]) * 24)
            entries.append(
                dict(
                    type="image",
                    file=filename,
                    id=i,
                    clip_id=3,
                    segment=0,
                    pts_us=1000 + i * 10,
                    width=4,
                    height=2,
                    rotation_degrees=90,
                    intrinsics=dict(fx=2 if i < 2 else 3, fy=2, cx=1.5, cy=0.5),
                    camera_to_anchor=c2a,
                    anchor_to_camera=a2c,
                )
            )
        entries.append(dict(type="summary", selected=3, segment=0, clip_id=3))
        (replay / "images.jsonl").write_text("".join(json.dumps(x) + "\n" for x in entries))
        return replay, entries

    def test_quaternion_rotation_exact_against_matrix(self):
        for camera in [
            (0, 0, 0, 1),
            (1, 0, 0, 0),
            (0, 1, 0, 0),
            (0, 0, 1, 0),
            (0.5, 0.5, 0.5, 0.5),
        ]:
            _, matrix = pinhole_transforms((1, 2, 3, *camera), (0, 0, 0, 0, 0, 0, 1))
            q = quaternion(matrix)
            v = (0.5, -0.35, 2)
            result = rotate(q[1:] + q[:1], v)
            for x, row in zip(result, matrix):
                self.assertAlmostEqual(x, sum(a * b for a, b in zip(row[:3], v)))
        with self.assertRaisesRegex(ValueError, "Reflected"):
            quaternion([[-1, 0, 0, 0], [0, 1, 0, 0], [0, 0, 1, 0], [0, 0, 0, 1]])

    def test_model_pose_and_pixel_origin(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            replay, entries = self.make_replay(root)
            a, b = root / "center", root / "corner"
            self.assertEqual(export_model(replay, a, "pixel-center")["cameras"], 2)
            self.assertEqual(export_model(replay, b, "pixel-corner")["images"], 3)
            ca = (a / "cameras.txt").read_text().splitlines()[1].split()
            cb = (b / "cameras.txt").read_text().splitlines()[1].split()
            self.assertEqual(ca[:6], cb[:6])
            self.assertEqual([float(x) for x in ca[6:]], [2, 1])
            self.assertEqual([float(x) for x in cb[6:]], [1.5, 0.5])
            rows = (a / "images.txt").read_text().splitlines()[1:]
            self.assertEqual(len(rows), 6)
            self.assertEqual(rows[1::2], ["", "", ""])
            self.assertEqual([r.split()[-2] for r in rows[::2]], ["1", "1", "2"])
            for i, row in enumerate(rows[::2]):
                parts = row.split()
                matrix = entries[i + 1]["anchor_to_camera"]
                self.assertEqual([float(x) for x in parts[5:8]], [r[3] for r in matrix[:3]])
            self.assertTrue(
                all(x.startswith("#") for x in (a / "points3D.txt").read_text().splitlines())
            )
            with self.assertRaises(FileExistsError):
                export_model(replay, a, "pixel-center")

    def test_reject_mixed_segment_and_cleanup(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            replay, entries = self.make_replay(root)
            entries[2]["segment"] = 1
            (replay / "images.jsonl").write_text("".join(json.dumps(x) + "\n" for x in entries))
            out = root / "model"
            with self.assertRaisesRegex(ValueError, "mixed"):
                export_model(replay, out, "pixel-center")
            self.assertFalse(out.exists())

    @unittest.skipUnless(importlib.util.find_spec("pycolmap"), "Optional actual COLMAP parser")
    def test_actual_colmap_text_parser(self):
        import pycolmap

        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            replay, entries = self.make_replay(root)
            out = root / "model"
            export_model(replay, out, "pixel-center")
            model = pycolmap.Reconstruction(str(out))
            self.assertEqual(len(model.cameras), 2)
            self.assertEqual(len(model.images), 3)
            self.assertEqual(len(model.points3D), 0)
            pixel = model.cameras[1].img_from_cam([0.5, 0.25, 2])
            for x, y in zip(pixel, (2.5, 1.25)):
                self.assertAlmostEqual(x, y)
            for i, entry in enumerate(entries[1:-1], 1):
                image = model.images[i]
                self.assertEqual(image.name, entry["file"])
                row = image.cam_from_world().matrix()
                for a, b in zip(row, entry["anchor_to_camera"][:3]):
                    for x, y in zip(a, b):
                        self.assertAlmostEqual(x, y)
                self.assertEqual(len(image.points2D), 0)


if __name__ == "__main__":
    unittest.main()
