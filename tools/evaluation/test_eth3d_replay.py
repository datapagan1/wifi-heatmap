import importlib.util
import json
import math
from pathlib import Path
import struct
import tempfile
import unittest

from tools.evaluation.eth3d_replay import (
    convert_scene,
    pose_matrices,
    read_cameras,
    read_images,
    safe_file,
)


CAMERA = "0 THIN_PRISM_FISHEYE 5 5 4 4 2.5 2.5 0 0 0 0 0 0 0 0\n"


class ETH3DParserTest(unittest.TestCase):
    def test_exact_known_pose_and_camera(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            (path / "cameras.txt").write_text("#camera\n" + CAMERA)
            q = math.sqrt(0.5)
            (path / "images.txt").write_text(
                f"#image\n2 {q} 0 {q} 0 1 2 3 0 dslr_images/img.jpg\n\n"
            )
            cameras = read_cameras(path / "cameras.txt")
            frame = read_images(path / "images.txt", cameras)[0]
            self.assertEqual(frame["id"], 2)
            self.assertEqual(frame["name"], "dslr_images/img.jpg")
            self.assertEqual(cameras[0]["params"][:4], [4, 4, 2.5, 2.5])
            w2c, c2w = frame["world_to_camera"], frame["camera_to_world"]
            for i, row in enumerate(w2c):
                for j, col in enumerate(zip(*c2w)):
                    self.assertAlmostEqual(sum(a * b for a, b in zip(row, col)), float(i == j))

    def test_refuse_wrong_grid_missing_observation_or_external(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            (path / "cameras.txt").write_text("0 PINHOLE 5 5 4 4 2.5 2.5\n")
            with self.assertRaisesRegex(ValueError, "distorted"):
                read_cameras(path / "cameras.txt")
            (path / "cameras.txt").write_text(CAMERA)
            cameras = read_cameras(path / "cameras.txt")
            (path / "images.txt").write_text("2 1 0 0 0 0 0 0 0 img.jpg\n")
            with self.assertRaisesRegex(ValueError, "observation"):
                read_images(path / "images.txt", cameras)
            with self.assertRaisesRegex(ValueError, "Unsafe"):
                safe_file(path, "../outside")
            with self.assertRaisesRegex(ValueError, "pose"):
                pose_matrices((0, 0, 0, 0), (1, 2, 3))


@unittest.skipUnless(
    all(importlib.util.find_spec(m) for m in ("pycolmap", "numpy", "PIL")),
    "Optional PyCOLMAP/NumPy/Pillow required",
)
class ETH3DActualRemapTest(unittest.TestCase):
    def build(self, root, invalid_center=False):
        from PIL import Image

        scene = root / "scene"
        calibration = scene / "dslr_calibration_jpg"
        calibration.mkdir(parents=True)
        (calibration / "cameras.txt").write_text(CAMERA)
        (calibration / "images.txt").write_text("2 1 0 0 0 0 0 0 0 img.png\n\n")
        images = scene / "images"
        images.mkdir()
        image = Image.new("RGB", (5, 5), (100, 120, 140))
        image.putpixel((2, 2), (200, 10, 20))
        image.save(images / "img.png")
        depth = root / "depth"
        depth.mkdir()
        values = [1.0] * 25
        values[12] = float("inf") if invalid_center else 2.0
        (depth / "img.png").write_bytes(struct.pack("<25f", *values))
        return scene, depth

    def test_center_ray_color_depth_and_pose_same_grid(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            scene, depth = self.build(root)
            output = root / "out"
            result = convert_scene(scene, depth, output, 5, 5)
            self.assertEqual(result["images"], 1)
            row = json.loads((output / "images.jsonl").read_text().splitlines()[1])
            self.assertEqual(row["intrinsics"], dict(fx=4.0, fy=4.0, cx=2.0, cy=2.0))
            raw = (output / row["files"]["rgb"]).read_bytes().split(b"\n", 3)[3]
            self.assertEqual(raw[36:39], bytes([200, 10, 20]))
            values = struct.unpack("<25f", (output / row["files"]["depth"]).read_bytes())
            self.assertEqual(values[12], 2)
            self.assertEqual((output / row["files"]["mask"]).read_bytes()[12], 1)
            self.assertEqual(
                row["camera_to_world"], [[1, 0, 0, 0], [0, 1, 0, 0], [0, 0, 1, 0], [0, 0, 0, 1]]
            )
            with self.assertRaises(FileExistsError):
                convert_scene(scene, depth, output, 5, 5)

    def test_unknown_center_not_filled_and_bad_dimensions_cleanup(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            scene, depth = self.build(root, invalid_center=True)
            out = root / "out"
            convert_scene(scene, depth, out, 5, 5)
            row = json.loads((out / "images.jsonl").read_text().splitlines()[1])
            values = struct.unpack("<25f", (out / row["files"]["depth"]).read_bytes())
            self.assertEqual(values[12], 0)
            self.assertEqual((out / row["files"]["mask"]).read_bytes()[12], 0)
            (depth / "img.png").write_bytes(b"bad")
            with self.assertRaisesRegex(ValueError, "byte count"):
                convert_scene(scene, depth, root / "bad", 5, 5)
            self.assertFalse((root / "bad").exists())


if __name__ == "__main__":
    unittest.main()
