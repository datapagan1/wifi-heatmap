import importlib.util
import tempfile
import unittest
from pathlib import Path

NUMPY = all(importlib.util.find_spec(name) for name in ("numpy", "scipy"))
NAMES = [
    *("x", "y", "z", "scale_0", "scale_1", "scale_2", "opacity", "rot_0", "rot_1", "rot_2"),
    *("rot_3", "f_dc_0", "f_dc_1", "f_dc_2", *(f"f_rest_{i}" for i in range(45))),
]


@unittest.skipUnless(NUMPY, "NumPy and SciPy are optional")
class SplatViewsTest(unittest.TestCase):
    def read(self, *splats):
        import numpy as np

        from tools.evaluation.splat_views import read_ply

        rows = [[{"rot_0": 1, **splat}.get(name, 0) for name in NAMES] for splat in splats]
        header = ["ply", "format binary_little_endian 1.0", f"element vertex {len(rows)}"]
        header += [f"property float {name}" for name in NAMES] + ["end_header", ""]
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder, "splat.ply")
            path.write_bytes("\n".join(header).encode() + np.array(rows, "<f4").tobytes())
            return read_ply(path)

    def test_near_splat_covers_the_far_one_at_its_place(self):
        import numpy as np

        from tools.evaluation.splat_views import draw

        size = {f"scale_{i}": -3 for i in range(3)}
        solid = {**size, "opacity": 20, "x": 0.5, "y": -0.25}
        near = {**solid, "z": 1, "f_dc_0": 2, "f_dc_1": -2, "f_dc_2": -2}
        far = {**solid, "z": 2, "x": 1, "y": -0.5, "f_dc_0": -2, "f_dc_1": 2, "f_dc_2": -2}
        behind = {**near, "z": -1}
        picture = draw(
            self.read(far, behind, near), (41, 41, 20, 20, 20.5, 20.5), np.eye(3), np.zeros(3)
        )
        np.testing.assert_allclose(picture[15, 30], [1, 0, 0], atol=0.07)
        self.assertEqual(picture[35, 5].tolist(), [0, 0, 0])

    def test_scores_and_values_that_are_not_finite(self):
        import numpy as np

        from tools.evaluation.splat_views import scores

        picture = np.random.default_rng(0).random((32, 32, 3)) / 2
        psnr, ssim = scores(picture + 0.1, picture)
        self.assertAlmostEqual(psnr, 20)
        self.assertLess(ssim, 1)
        self.assertAlmostEqual(scores(picture + 1e-9, picture)[1], 1)
        with self.assertRaises(ValueError):
            self.read({"z": float("nan")})


if __name__ == "__main__":
    unittest.main()
