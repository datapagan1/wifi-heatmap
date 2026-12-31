import copy
import json
import math
import statistics
import struct
import tempfile
import unittest
from pathlib import Path

from tools.evaluation.fixture import (
    DOORS,
    HELDOUT_DOORS,
    HELDOUT_PATH,
    HELDOUT_WALLS,
    WALLS,
    dot,
    frame_poses,
    layout_definition,
    pose,
    render,
    scene,
    trace,
    validate_geometry,
    write_fixture,
)


class FixtureTest(unittest.TestCase):
    def test_explicit_door_and_lintel(self):
        surfaces = scene(False)
        door = trace(surfaces, (-2, 1.5, 0.9), (1, 0, 0))
        wall = trace(surfaces, (-2, 1.5, 2), (1, 0, 0))
        lintel = trace(surfaces, (-2, 2.3, 0.9), (1, 0, 0))
        self.assertEqual((door[0], door[-1].label), (6, 2))
        self.assertEqual((wall[0], wall[-1].label), (2, 6))
        self.assertEqual((lintel[0], lintel[-1].label), (2, 10))

    def test_calibration_and_normal(self):
        # Odd resolution gives a center pixel exactly on the principal ray.
        f = render((-2, 1.5, 0.9), 90, 9, 9, False, False, 0)
        i = 4 * 9 + 4
        self.assertEqual(f["depth"][i], 6000)
        self.assertEqual(f["labels"][i], 2)
        for actual, expected in zip(f["normals"][i * 3 : i * 3 + 3], (0, 0, -1)):
            self.assertAlmostEqual(actual, expected)
        _, c2w, w2c = pose((-2, 1.5, 0.9), 90)
        world = [dot(row, (0, 0, 6, 1)) for row in c2w]
        for actual, expected in zip(world, (4, 1.5, 0.9, 1)):
            self.assertAlmostEqual(actual, expected)
        camera = [dot(row, world) for row in w2c]
        for actual, expected in zip(camera, (0, 0, 6, 1)):
            self.assertAlmostEqual(actual, expected)

    def test_plan_cannot_be_mirrored_or_rotated_to_match(self):
        def canonical(lines, transform):
            return {tuple(sorted(transform(*point) for point in line)) for line in lines}

        # About the bounding-box center, not just the origin.
        for transform in (lambda x, z: (1 - x, z), lambda x, z: (x, -z), lambda x, z: (1 - x, -z)):
            original = canonical(WALLS + DOORS, lambda x, z: (x, z))
            self.assertNotEqual(original, canonical(WALLS + DOORS, transform))

    def test_shading_reveals_blank_corner_without_changing_geometry(self):
        shaded = render((2, 1.5, 1), 45, 17, 17, False, False, 42)
        flat = render((2, 1.5, 1), 45, 17, 17, False, False, 42, flat=True)
        for key in ("depth", "normals", "labels", "sparse", "confidence"):
            self.assertEqual(shaded[key], flat[key])
        self.assertIn(2, shaded["labels"])
        self.assertIn(3, shaded["labels"])

        def colors(f, label):
            return {f["rgb"][i * 3 : i * 3 + 3] for i, v in enumerate(f["labels"]) if v == label}

        self.assertNotEqual(colors(shaded, 2), colors(shaded, 3))
        self.assertEqual(colors(flat, 2), colors(flat, 3))

    def test_tilted_pose_is_rigid_and_projects_forward(self):
        columns, c2w, w2c = pose((0.4, 1.5, 0.6), 205, -12)
        for i, a in enumerate(columns):
            for j, b in enumerate(columns):
                self.assertAlmostEqual(dot(a, b), float(i == j))
        world = [dot(row, (0.5, 0.2, 2, 1)) for row in c2w]
        for actual, expected in zip([dot(row, world) for row in w2c], (0.5, 0.2, 2, 1)):
            self.assertAlmostEqual(actual, expected)
        self.assertLess(columns[2][1], 0)

    def test_sparse_depth_contains_frame_wide_bias(self):
        f = render((-2, 1.5, 0.9), 90, 64, 48, False, True, 123)
        errors = [(s - z) / 1000 for s, z in zip(f["sparse"], f["depth"]) if s]
        self.assertAlmostEqual(statistics.mean(errors), f["frame_bias_m"], delta=0.004)
        self.assertGreater(abs(f["frame_bias_m"]), 0.01)
        self.assertAlmostEqual(statistics.stdev(errors), 0.02, delta=0.004)

    def test_partition_has_two_faces_but_open_door_and_jamb(self):
        surfaces = scene(False, 0.2)
        left = trace(surfaces, (-2, 1.5, 2), (1, 0, 0))
        right = trace(surfaces, (2, 1.5, 2), (-1, 0, 0))
        door = trace(surfaces, (-2, 1.5, 0.9), (1, 0, 0))
        jamb = trace(surfaces, (0, 1.5, 0.9), (0, 0, 1))
        self.assertAlmostEqual(left[0], 1.9)
        self.assertAlmostEqual(right[0], 1.9)
        self.assertEqual((door[0], door[-1].label), (6, 2))
        self.assertAlmostEqual(jamb[0], 0.5)
        self.assertEqual(jamb[-1].label, 6)

    def test_heldout_perpendicular_openings_and_l_footprint(self):
        surfaces = scene(False, layout="heldout")
        # Plan path passes two openings without crossing a solid wall.
        through_x = trace(surfaces, (2, 1.5, -0.1), (-1, 0, 0))
        through_z = trace(surfaces, (-2.7, 1.5, 0), (0, 0, 1))
        solid_x = trace(surfaces, (2, 1.5, -1), (-1, 0, 0))
        solid_z = trace(surfaces, (-1.6, 1.5, 0), (0, 0, 1))
        self.assertAlmostEqual(through_x[0], 6)
        self.assertAlmostEqual(through_z[0], 4)
        self.assertAlmostEqual(solid_x[0], 2.925)
        self.assertAlmostEqual(solid_z[0], 0.925)
        # Missing northeast quadrant has no imaginary floor or ceiling.
        self.assertIsNone(trace(surfaces, (2, 1.5, 2), (0, -1, 0)))
        self.assertIsNone(trace(surfaces, (2, 1.5, 2), (0, 1, 0)))
        self.assertAlmostEqual(trace(surfaces, (-2, 1.5, 2), (0, -1, 0))[0], 1.5)

    def test_heldout_manifest_and_all_views_are_inside(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "heldout"
            m = write_fixture(path, 16, 12, layout="heldout")
            self.assertEqual(m["layout"], "heldout")
            self.assertEqual(m["partition_thickness_m"], 0.15)
            self.assertEqual(m["random_seed_base"], 9000)
            self.assertEqual(m["walls_xz_m"], HELDOUT_WALLS)
            self.assertEqual(m["doors_xz_m"], HELDOUT_DOORS)
            self.assertEqual(m["route_xyz_m"], HELDOUT_PATH)
            self.assertEqual(len(m["frames"]), 32)
            for f in m["frames"]:
                depths = struct.unpack("<192H", (path / f["files"]["depth"]).read_bytes())
                self.assertTrue(all(d > 0 for d in depths), f["id"])
                for got, want in zip(f["camera_to_anchor"][:3], f["position_xyz_m"]):
                    self.assertAlmostEqual(got[3], want)
            with self.assertRaisesRegex(ValueError, "Unknown"):
                write_fixture(Path(temp) / "bad", layout="invalid")

    def test_walking_return_retraces_and_verifies_exact_endpoint(self):
        definition = layout_definition("random-41000")
        outward = frame_poses(definition, "walking")
        returning = frame_poses(definition, "walking-return")
        self.assertEqual(len(returning), 2 * len(outward) - 1)
        self.assertEqual(returning[0][0], returning[-1][0])
        for (a, _, _), (b, _, _) in zip(returning, reversed(returning)):
            self.assertLess(math.dist(a, b), 1e-12)
        self.assertTrue(
            all(math.dist(a[0], b[0]) <= 0.30 + 1e-12 for a, b in zip(returning, returning[1:]))
        )
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "return"
            write_fixture(path, 8, 8, layout="random-41000", camera="walking-return")
            manifest = json.loads((path / "fixture.json").read_text())
            validate_geometry(manifest)
            self.assertEqual(manifest["route_xyz_m"][0], manifest["route_xyz_m"][-1])
            self.assertEqual(
                manifest["frames"][0]["position_xyz_m"], manifest["frames"][-1]["position_xyz_m"]
            )
            for field in ("route", "position", "profile"):
                broken = copy.deepcopy(manifest)
                if field == "route":
                    broken["route_xyz_m"].pop()
                elif field == "position":
                    broken["frames"][-1]["position_xyz_m"][0] += 0.1
                else:
                    broken["camera_profile"] = "walking"
                with self.subTest(field=field), self.assertRaises(ValueError):
                    validate_geometry(broken)

    def test_texture_does_not_change_truth_geometry(self):
        blank = render((-2, 1.5, 0), 0, 32, 24, True, False, 42)
        textured = render((-2, 1.5, 0), 0, 32, 24, True, True, 42)
        for key in ("depth", "normals", "labels", "camera_to_anchor"):
            self.assertEqual(blank[key], textured[key])
        self.assertNotEqual(blank["rgb"], textured["rgb"])
        self.assertGreater(
            sum(bool(v) for v in textured["sparse"]), sum(bool(v) for v in blank["sparse"])
        )
        for z, confidence in zip(blank["sparse"], blank["confidence"]):
            self.assertEqual(bool(z), bool(confidence))

    def test_export_is_deterministic_and_does_not_overwrite(self):
        with tempfile.TemporaryDirectory() as temp:
            a, b = Path(temp) / "a", Path(temp) / "b"
            m = write_fixture(a, 8, 8)
            write_fixture(b, 8, 8)
            self.assertEqual(len(m["frames"]), 24)
            self.assertEqual(
                json.loads(json.dumps(m)), json.loads((a / "fixture.json").read_text())
            )
            self.assertEqual(
                sorted(x.name for x in a.iterdir()), sorted(x.name for x in b.iterdir())
            )
            for path in a.iterdir():
                self.assertEqual(path.read_bytes(), (b / path.name).read_bytes())
            frame = m["frames"][0]["files"]
            self.assertEqual(len((a / frame["depth"]).read_bytes()), 128)
            self.assertEqual(len(struct.unpack("<192f", (a / frame["normals"]).read_bytes())), 192)
            with self.assertRaises(FileExistsError):
                write_fixture(a, 8, 8)


if __name__ == "__main__":
    unittest.main()
