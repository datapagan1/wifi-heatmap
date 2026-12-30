import json
import math
import tempfile
import unittest
from pathlib import Path

from tools.evaluation.alignment import apply, compare, fit_rigid_yaw
from tools.evaluation.fixture import write_fixture
from tools.evaluation.pose import generate_drift, multiply
from tools.reconstruction.tsdf import write_ply


class AlignmentTest(unittest.TestCase):
    def test_known_global_shift_and_yaw_applies_to_every_artifact(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            fixture = root / "fixture"
            manifest = write_fixture(fixture, 8, 8, layout="heldout")
            overrides = root / "poses.json"
            generate_drift(fixture, overrides, 0, 0)
            data = json.loads(overrides.read_text())
            theta = 0.3
            c, s = math.cos(theta), math.sin(theta)
            transform = [[c, 0, -s, 1.2], [0, 1, 0, 0.4], [s, 0, c, -0.7], [0, 0, 0, 1]]
            inverse = [
                [c, 0, s, -c * 1.2 + s * 0.7],
                [0, 1, 0, -0.4],
                [-s, 0, c, s * 1.2 + c * 0.7],
                [0, 0, 0, 1],
            ]
            for f in data["poses"]:
                f["camera_to_anchor"] = multiply(transform, f["camera_to_anchor"])
                f["anchor_to_camera"] = multiply(f["anchor_to_camera"], inverse)
            overrides.write_text(json.dumps(data))
            plan = root / "plan.json"

            def shift(lines):
                return [
                    [(p[0], p[2]) for p in (apply(transform, (x, 0, z)) for x, z in line)]
                    for line in lines
                ]

            plan.write_text(
                json.dumps(
                    dict(
                        walls_xz_m=shift(manifest["walls_xz_m"]),
                        doors_xz_m=shift(manifest["doors_xz_m"]),
                    )
                )
            )
            surface = root / "surface.ply"
            # Three actual world surface locations, shifted consistently with poses.
            write_ply(surface, [apply(transform, p) for p in ((-4, 1, -1), (3, 1, 0), (0, 1, 3))])
            r = compare(fixture, overrides, [0, 28], surface=surface, plan=plan)
            subset = r["nonfit_pose_comparison"]
            self.assertGreater(subset["absolute_translation_m"]["rmse"], 0.5)
            self.assertAlmostEqual(subset["aligned_translation_m"]["rmse"], 0, places=6)
            self.assertAlmostEqual(subset["aligned_rotation_deg"]["rmse"], 0, places=5)
            self.assertEqual(subset["expected_nonfit_wifi_links"], 6)
            self.assertAlmostEqual(subset["aligned_wifi_horizontal_m"]["rmse"], 0, places=6)
            self.assertEqual(r["aligned_plan"]["doors"]["recall"], 1)
            self.assertAlmostEqual(r["aligned_plan"]["wall_precision"]["fraction"], 1)
            self.assertEqual(r["aligned_surface"]["thresholds"][0]["precision"]["fraction"], 1)
            self.assertEqual(r["aligned_surface"]["alignment"], "secondary_gravity_rigid")

    def test_shape_distortion_cannot_be_scaled_away(self):
        a = [(0, 0, 0), (2, 0, 0), (0, 0, 2)]
        b = [(0, 0, 0), (4, 0, 0), (0, 0, 4)]
        matrix = fit_rigid_yaw(b, a)
        p, q = apply(matrix, b[0]), apply(matrix, b[1])
        self.assertAlmostEqual(math.dist(p, q), 4)
        self.assertNotAlmostEqual(math.dist(p, q), math.dist(a[0], a[1]))

    def test_degenerate_or_duplicate_anchor_refused(self):
        with self.assertRaisesRegex(ValueError, "spread"):
            fit_rigid_yaw([(0, 0, 0), (0, 1, 0)], [(1, 0, 0), (1, 1, 0)])
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            fixture = root / "fixture"
            output = root / "poses.json"
            write_fixture(fixture, 8, 8)
            generate_drift(fixture, output, 0.5, 6)
            with self.assertRaisesRegex(ValueError, "distinct"):
                compare(fixture, output, [0, 0])
            with self.assertRaisesRegex(ValueError, "spread"):
                compare(fixture, output, [0, 1])


if __name__ == "__main__":
    unittest.main()
