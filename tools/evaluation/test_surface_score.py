import json
from pathlib import Path
import tempfile
import unittest

from tools.evaluation.fixture import Surface, write_fixture
from tools.evaluation.surface_score import (
    cell,
    coverage,
    distance_to_surface,
    precision,
    read_ply,
    representatives,
    report,
)
from tools.reconstruction.tsdf import write_ply


class ScoreTest(unittest.TestCase):
    def test_distance_is_to_face_not_filled_cabinet(self):
        face = Surface(0, 0, (0, 0, 0), (1, 1, 1), (0, 0, 0), 9)
        self.assertAlmostEqual(distance_to_surface((0.5, 0.5, 0.5), face), 0.5)
        self.assertAlmostEqual(distance_to_surface((0, 0.5, 1.5), face), 0.5)
        self.assertEqual(precision([(0, 0.5, 0.5), (0.5, 0.5, 0.5)], [face], 0.1)["fraction"], 0.5)
        self.assertIsNone(precision([], [face], 0.1)["fraction"])

    def test_coverage_across_bin_boundary_and_unknown(self):
        truth = {
            (1, cell((-0.01, 0, 0), 0.05)): (-0.01, 0, 0),
            (2, cell((1, 0, 0), 0.05)): (1, 0, 0),
        }
        result = coverage([(0.01, 0, 0)], truth, 0.05)
        self.assertEqual(result["fraction"], 0.5)
        self.assertEqual(result["by_label"]["1"]["fraction"], 1)
        self.assertEqual(result["by_label"]["2"]["fraction"], 0)
        self.assertEqual(coverage([], truth, 0.05)["fraction"], 0)

    def test_prediction_density_dedup_is_order_independent(self):
        points = [(0.01, 0, 0), (0.025, 0, 0), (1, 0, 0), (0.025, 0, 0)]
        a = representatives(points, 0.05)
        b = representatives(reversed(points), 0.05)
        self.assertEqual(a, b)
        self.assertEqual(a, [(0.025, 0, 0), (1, 0, 0)])

    def test_complete_report_empty_prediction_not_perfect(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "fixture"
            write_fixture(path, 8, 8)
            result = report(path, [], [0.1])["thresholds"][0]
            self.assertIsNone(result["precision"]["fraction"])
            self.assertEqual(result["visible_coverage"]["fraction"], 0)
            self.assertGreater(result["visible_coverage"]["visible_samples"], 0)
            manifest_path = path / "fixture.json"
            data = json.loads(manifest_path.read_text())
            data["walls_xz_m"][0][0][0] -= 1
            manifest_path.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "geometry"):
                report(path, [], [0.1])

    def test_thickness_metadata_selects_actual_wall_faces(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "thick"
            write_fixture(path, 8, 8, partition_thickness=0.2)
            result = report(path, [(0.1, 1, 2), (-0.1, 1, 2)], [0.01])["thresholds"][0]
            self.assertEqual(result["precision"]["fraction"], 1)
            manifest_path = path / "fixture.json"
            data = json.loads(manifest_path.read_text())
            self.assertEqual(data["partition_thickness_m"], 0.2)
            data["partition_thickness_m"] = 0
            manifest_path.write_text(json.dumps(data))
            result = report(path, [(0.1, 1, 2), (-0.1, 1, 2)], [0.01])["thresholds"][0]
            self.assertEqual(result["precision"]["fraction"], 0)

    def test_heldout_uses_distinct_geometry_and_finite_faces(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "heldout"
            write_fixture(path, 8, 8, layout="heldout")
            # A point on the east wall of the northern room, two true partition faces,
            # and one point in the missing L-shaped quadrant (no floor).
            result = report(path, [(0, 1, 2), (-0.925, 1, -1), (-1.075, 1, -1), (2, 0, 2)], [0.01])
            self.assertEqual(result["layout"], "heldout")
            self.assertEqual(result["partition_thickness_m"], 0.15)
            self.assertEqual(result["thresholds"][0]["precision"]["fraction"], 0.75)
            manifest_path = path / "fixture.json"
            data = json.loads(manifest_path.read_text())
            data["layout"] = "development"
            manifest_path.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "geometry"):
                report(path, [], [0.1])

    def test_ply_exact_xyz_and_reject_trailing(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "surface.ply"
            write_ply(path, [(0, 1, 2)])
            self.assertEqual(read_ply(path), [(0, 1, 2)])
            with path.open("a") as out:
                out.write("1 2 3\n")
            with self.assertRaises(ValueError):
                read_ply(path)


if __name__ == "__main__":
    unittest.main()
