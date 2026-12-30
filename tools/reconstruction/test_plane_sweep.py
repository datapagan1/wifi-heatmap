import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

from tools.reconstruction.plane_sweep import read_index, predict_all, score, metrics, warp, zncc


def write_index(root, rows, origin="integer_center"):
    header = dict(
        type="header",
        schema_version=1,
        camera_axes="opencv_right_down_forward",
        pixel_origin=origin,
    )
    payload = [header, *rows, dict(type="summary", images=len(rows))]
    (root / "images.jsonl").write_text("".join(json.dumps(row) + "\n" for row in payload))


class PlaneSweepIndexTest(unittest.TestCase):
    def test_require_declared_integer_center_origin(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            write_index(path, [dict(type="image")], origin="pixel_corner")
            with self.assertRaisesRegex(ValueError, "integer-center"):
                read_index(path)


@unittest.skipUnless(
    all(importlib.util.find_spec(m) for m in ("numpy", "scipy", "PIL")),
    "Optional NumPy/SciPy/Pillow required",
)
class PlaneSweepTest(unittest.TestCase):
    def scene(self, root, flat=False):
        import numpy as np
        from PIL import Image

        rows = []
        h, w = 48, 80
        texture = np.random.default_rng(413).integers(0, 256, (h, w + 32), dtype=np.uint8)
        for i, shift in enumerate((0, 8, -8), 1):
            t = shift / 40
            c2w = np.eye(4)
            c2w[0, 3] = t
            w2c = np.eye(4)
            w2c[0, 3] = -t
            name = f"image-{i:05d}.png"
            image = (
                np.full((h, w), 120, dtype=np.uint8)
                if flat
                else texture[:, 16 + shift : 16 + shift + w]
            )
            Image.fromarray(image).save(root / name)
            rows.append(
                dict(
                    type="image",
                    id=i,
                    width=w,
                    height=h,
                    camera_to_world=c2w.tolist(),
                    world_to_camera=w2c.tolist(),
                    intrinsics=dict(fx=80, fy=80, cx=(w - 1) / 2, cy=(h - 1) / 2),
                    files=dict(rgb=name, depth=f"{i}.ref", mask=f"{i}.mask"),
                    valid_depth_pixels=h * w,
                )
            )
        write_index(root, rows)
        return rows

    def test_identity_warp_and_flat_texture_rejected(self):
        import numpy as np

        h, w = 16, 18
        target = np.random.default_rng(12).random((h, w), dtype=np.float32)
        x, y = np.meshgrid(np.arange(w), np.arange(h))
        rays = np.column_stack((x.ravel(), y.ravel(), np.ones(w * h)))
        sample, valid = warp(target, np.eye(4), rays, 2, dict(fx=1, fy=1, cx=0, cy=0), (h, w))
        np.testing.assert_array_equal(sample[valid], target[valid])
        np.testing.assert_allclose(zncc(target, sample, valid)[3:-3, 3:-3], 0, atol=2e-6)
        self.assertTrue(np.isinf(zncc(np.ones((h, w)), np.ones((h, w)), valid)).all())

    def test_prediction_rgb_only_and_known_two_metre_plane(self):
        import numpy as np

        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp) / "rgb"
            root.mkdir()
            rows = self.scene(root)
            output = root.parent / "out"
            # Truth is deliberately absent during inference.
            predict_all(root, output, ids=[1])
            pred = np.fromfile(output / "image-00001.depth", dtype="<f4").reshape(48, 80)
            interior = pred[6:-6, 16:-16]
            valid = interior > 0
            self.assertGreater(valid.mean(), 0.7)
            self.assertLess(float(np.median(np.abs(interior[valid] - 2))), 0.05)
            for row in rows:
                np.full((48, 80), 2, dtype="<f4").tofile(root / row["files"]["depth"])
                np.ones((48, 80), dtype="u1").tofile(root / row["files"]["mask"])
            result = score(root, output)
            self.assertGreater(result["summary"]["coverage"]["median"], 0.5)
            self.assertLess(result["summary"]["median_m"]["median"], 0.05)
            with (root / rows[1]["files"]["rgb"]).open("ab") as stream:
                stream.write(b"changed")
            with self.assertRaisesRegex(ValueError, "source RGB"):
                score(root, output)

    def test_flat_scene_produces_unknown(self):
        import numpy as np

        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp) / "rgb"
            root.mkdir()
            self.scene(root, flat=True)
            out = root.parent / "out"
            result = predict_all(root, out, ids=[1])
            self.assertEqual(result["predicted_pixels"], 0)
            self.assertTrue((np.fromfile(out / "image-00001.depth", dtype="<f4") == 0).all())

    def test_score_coverage_and_no_overlap(self):
        import numpy as np

        truth = np.array([1.0, 2.0, 3.0, 0.0])
        pred = np.array([1.05, 0, 3.3, 1.0])
        mask = np.array([1, 1, 1, 0])
        result = metrics(truth, pred, mask)
        self.assertAlmostEqual(result["coverage"], 2 / 3)
        self.assertAlmostEqual(result["median_m"], 0.175)
        self.assertEqual(result["precision_10cm"], 0.5)
        self.assertIsNone(metrics(truth, np.zeros(4), mask)["median_m"])
        with self.assertRaisesRegex(ValueError, "inconsistent"):
            metrics(truth, pred, np.ones(4))


if __name__ == "__main__":
    unittest.main()
