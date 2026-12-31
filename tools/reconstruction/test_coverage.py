import csv
import hashlib
import itertools
import json
import random
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.evaluation.fixture import layout_definition, render
from tools.reconstruction.coverage import Coverage, observe_recording, ray_cells

FIXTURE = Path(__file__).parents[1] / "fixtures" / "capture-v1"
IDENTITY = [[1, 0, 0, 0], [0, 1, 0, 0], [0, 0, 1, 0], [0, 0, 0, 1]]


def axial(grid, depth, confidence=255):
    grid.integrate([depth], 1, 1, dict(fx=1, fy=1, cx=0, cy=0), IDENTITY, [confidence])


class RayTest(unittest.TestCase):
    def test_corner_and_boundary_contacts(self):
        shape = (3, 3, 3)
        diagonal = [(0, 0, 0), (1, 1, 1), (2, 2, 2)]
        self.assertEqual(list(ray_cells((-1, -1, -1), (4, 4, 4), shape)), diagonal)
        self.assertEqual(list(ray_cells((4, 4, 4), (-1, -1, -1), shape)), diagonal[::-1])
        self.assertEqual(list(ray_cells((-1, 3, 1), (4, 3, 1), shape)), [])
        self.assertEqual(
            list(ray_cells((-1, 0, 1), (4, 0, 1), shape)), [(0, 0, 1), (1, 0, 1), (2, 0, 1)]
        )
        self.assertEqual(list(ray_cells((-2, 0, 0), (0, 0, 0), shape)), [])
        self.assertEqual(list(ray_cells((1, 1, 1), (1, 1, 1), shape)), [])

    def test_randomized_independent_cell_intersections(self):
        rng = random.Random(255)
        shape = (4, 3, 5)
        for _ in range(500):
            a, b = [tuple(rng.uniform(-2, n + 2) for n in shape) for _ in range(2)]
            expected = set()
            # Independent per-cell slab intersection, not the plane-split implementation.
            for cell in itertools.product(*(range(n) for n in shape)):
                lower, upper = [], []
                for x, y, i in zip(a, b, cell):
                    t0, t1 = sorted(((i - x) / (y - x), (i + 1 - x) / (y - x)))
                    lower.append(t0)
                    upper.append(t1)
                if min(1, *upper) > max(0, *lower):
                    expected.add(cell)
            actual = list(ray_cells(a, b, shape))
            self.assertEqual(set(actual), expected)
            self.assertEqual(len(actual), len(expected))


class CoverageTest(unittest.TestCase):
    def test_endpoint_margin_unknown_behind_and_conflicting_later_picture(self):
        grid = Coverage((-0.5, -0.5, 0), (1, 1, 6), 1, 1, margin_m=0.25)
        axial(grid, 2200)
        self.assertEqual(grid.surface, {(0, 0, 2): 1})
        self.assertEqual(grid.free, {(0, 0, 0): 1, (0, 0, 1): 1})
        axial(grid, 4200)
        report = grid.report()
        self.assertEqual(
            report["bands"][0]["cells"], dict(surface=1, free=3, conflicting=1, unknown=1)
        )
        self.assertEqual(grid.free[(0, 0, 2)], 1)
        self.assertEqual(grid.surface[(0, 0, 2)], 1)
        self.assertNotIn((0, 0, 5), grid.free)

    def test_strict_raw_confidence_and_picture_counts(self):
        grid = Coverage((-0.5, -0.5, 0), (1, 1, 6), 1, 1)
        axial(grid, 2000, 127)
        axial(grid, 0, 255)
        self.assertEqual(grid.report()["observed_cells"], [])
        # Multiple valid rays landing in the same cell count as one picture.
        grid.integrate([2200] * 4, 2, 2, dict(fx=100, fy=100, cx=0.5, cy=0.5), IDENTITY, [128] * 4)
        self.assertEqual(grid.surface, {(0, 0, 2): 1})
        self.assertEqual(max(grid.free.values()), 1)
        self.assertEqual(grid.frames, 3)
        self.assertEqual((grid.valid_pixels, grid.invalid_pixels), (4, 2))
        with self.assertRaisesRegex(ValueError, "confidence"):
            grid.integrate([1000], 1, 1, dict(fx=1, fy=1, cx=0, cy=0), IDENTITY, None)
        with self.assertRaisesRegex(ValueError, "Nonrigid"):
            grid.integrate(
                [1000], 1, 1, dict(fx=1, fy=1, cx=0, cy=0), [[2, 0, 0, 0], *IDENTITY[1:]], [255]
            )
        self.assertEqual(grid.frames, 3)

    def test_hit_outside_roi_can_traverse_but_never_create_surface(self):
        grid = Coverage((-0.5, -0.5, 1), (1, 1, 3), 1, 1)
        axial(grid, 4200)
        self.assertEqual(grid.surface, {})
        self.assertEqual(grid.free, {(0, 0, i): 1 for i in range(3)})

    def test_furnished_development_home_partial_direction_and_native_missing_pixels(self):
        layout = "random-11000"
        d = layout_definition(layout)
        # One viewed direction, then the opposite: no walls/candidates are supplied.
        grid = Coverage((-8, 0, -8), (64, 6, 64), 0.25, 0.5)
        pos = d["route_xyz_m"][0]
        for j, yaw in enumerate((0, 180)):
            frame = render(pos, yaw, 33, 25, True, True, 11000 + j, layout=layout)
            prior = set(grid.surface) | set(grid.free)
            grid.integrate(
                frame["sparse"],
                33,
                25,
                frame["calibration"],
                frame["camera_to_anchor"],
                frame["confidence"],
            )
            seen = set(grid.surface) | set(grid.free)
            self.assertTrue(prior < seen)
            self.assertLess(len(seen), 64 * 6 * 64)
            self.assertGreater(grid.invalid_pixels, 0)
            self.assertTrue(all(0 < n <= grid.frames for n in grid.surface.values()))
        report = grid.report()
        for band in report["bands"]:
            self.assertEqual(sum(band["cells"].values()), 64 * 64)
            self.assertEqual(sum(band["area_m2"].values()), 256)
        self.assertGreater(sum(b["cells"]["unknown"] for b in report["bands"]), 0)

    def test_furnished_occluder_single_truth_ray_keeps_behind_unknown(self):
        layout = "random-11000"
        pos = layout_definition(layout)["route_xyz_m"][0]
        frame = render(pos, 180, 33, 25, True, True, 11000, layout=layout)
        pixel = next(i for i, label in enumerate(frame["labels"]) if label == 210)
        # Controlled oracle depth, exactly one furniture endpoint; all other pixels absent.
        depth, confidence = [0] * (33 * 25), bytearray(33 * 25)
        depth[pixel], confidence[pixel] = frame["depth"][pixel], 255
        grid = Coverage((-8, 0, -8), (64, 6, 64), 0.25, 0.5)
        grid.integrate(depth, 33, 25, frame["calibration"], frame["camera_to_anchor"], confidence)
        self.assertEqual(len(grid.surface), 1)
        self.assertGreater(len(grid.free), 0)
        v, u = divmod(pixel, 33)
        lens = frame["calibration"]
        # Half a metre farther on the same axial ray, behind the cabinet.
        z = depth[pixel] / 1000 + 0.5
        camera = ((u - lens["cx"]) * z / lens["fx"], (v - lens["cy"]) * z / lens["fy"], z, 1)
        world = tuple(
            sum(a * b for a, b in zip(row, camera)) for row in frame["camera_to_anchor"][:3]
        )
        behind = tuple(int(i // 1) for i in grid.grid_point(world))
        self.assertTrue(all(0 <= i < n for i, n in zip(behind, grid.shape)))
        self.assertNotIn(behind, grid.surface)
        self.assertNotIn(behind, grid.free)

    def test_invalid_bounds_and_positive_margin(self):
        for shape in ((0, 1, 1), (True, 1, 1), (2_000_001, 1, 1)):
            with self.assertRaises(ValueError):
                Coverage((0, 0, 0), shape, 1, 1)
        with self.assertRaises(ValueError):
            Coverage((0, 0, 0), (1, 1, 1), 1, 1, margin_m=0)


class RecordingCoverageTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.source = self.root / "capture"
        shutil.copytree(FIXTURE, self.source)
        self.output = self.root / "coverage.json"

    def snapshot(self):
        return {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in self.source.iterdir()}

    def run_report(self, **kw):
        settings = dict(segment=0, origin=(-2, -2, -4), shape=(16, 8, 16), cell_m=0.25, band_m=0.5)
        settings.update(kw)
        return observe_recording(self.source, self.output, **settings)

    def test_exact_recording_provenance_repeat_and_no_overwrite(self):
        before = self.snapshot()
        result = self.run_report()
        self.assertEqual(self.snapshot(), before)
        self.assertEqual(result["pictures"], 1)
        self.assertEqual(result["source"]["declared_inputs"], ["poses", "raw_depth"])
        self.assertTrue(result["source"]["capture_complete"])
        self.assertEqual(json.loads(self.output.read_text()), result)
        self.assertGreater(result["valid_pixels"], 0)
        data = self.output.read_bytes()
        with self.assertRaises(ValueError):
            self.run_report()
        self.output = self.root / "repeat.json"
        self.run_report()
        self.assertEqual(self.output.read_bytes(), data)

    def test_wrong_segment_unlinked_pose_and_source_change_rejected(self):
        with self.assertRaisesRegex(ValueError, "lacks"):
            self.run_report(segment=1)
        self.assertFalse(self.output.exists())
        path = self.source / "depth.csv"
        with path.open(newline="") as stream:
            reader = csv.DictReader(stream)
            rows, fields = list(reader), reader.fieldnames
        rows[0]["pose_id"] = ""
        with path.open("w", newline="") as out:
            writer = csv.DictWriter(out, fieldnames=fields, lineterminator="\n")
            writer.writeheader()
            writer.writerows(rows)
        with self.assertRaisesRegex(ValueError, "No fresh tracked"):
            self.run_report()
        self.assertFalse(self.output.exists())
        shutil.copyfile(FIXTURE / "depth.csv", path)
        original = Coverage.integrate

        def changed(grid, *args):
            original(grid, *args)
            with (self.source / "manifest.json").open("a") as out:
                out.write("\n")

        with patch.object(Coverage, "integrate", changed), self.assertRaises(ValueError):
            self.run_report()
        self.assertFalse(self.output.exists())

    def test_recovered_report_flag_and_no_source_tree_output(self):
        (self.source / "complete.json").unlink()
        result = self.run_report()
        self.assertFalse(result["source"]["capture_complete"])
        self.output = self.source / "forbidden.json"
        with self.assertRaises(ValueError):
            self.run_report()
        self.assertFalse(self.output.exists())


if __name__ == "__main__":
    unittest.main()
