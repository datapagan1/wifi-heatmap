import copy
import json
import math
import tempfile
import unittest
from pathlib import Path

from tools.evaluation.fixture import (
    concentrated_samples,
    fixture_condition,
    frame_poses,
    layout_definition,
    material_shade,
    pose,
    render,
    rgb_edge_mask,
    scene,
    trace,
    validate_geometry,
    write_fixture,
)
from tools.evaluation.homes import (
    DEVELOPMENT_SEEDS,
    HELDOUT_SEEDS,
    TOPOLOGIES,
    pt_distance,
    random_definition,
    split_manifest,
)
from tools.evaluation.plan_score import plan_report
from tools.evaluation.surface_score import report


def true_returns(poses, shift=0):
    """Later pictures that see an earlier view again: 20 s apart, within 1 m and 30 degrees."""
    views = [
        (p, [v for column in pose(p, yaw, pitch)[0] for v in column]) for p, yaw, pitch in poses
    ]
    # Angle of the whole relative rotation, not only between the viewing directions.
    least_trace = 1 + 2 * math.cos(math.radians(30))
    return sum(
        any(
            math.dist((p[0] + shift, *p[1:]), q) <= 1
            and sum(a * b for a, b in zip(u, v)) >= least_trace
            for p, u in views[: max(0, j - 19)]
        )
        for j, (q, v) in enumerate(views)
    )


class RevisitWalkTest(unittest.TestCase):
    def test_revisit_sees_the_start_again_and_one_way_never_does(self):
        for seed in DEVELOPMENT_SEEDS:
            with self.subTest(seed=seed):
                poses = frame_poses(layout_definition(f"random-{seed}"), "walking-revisit")
                (start, yaw, pitch), (end, last_yaw, last_pitch) = poses[0], poses[-1]
                self.assertAlmostEqual(math.dist(start, end), 0.3)
                self.assertAlmostEqual((last_yaw - yaw) % 360, 10)
                self.assertAlmostEqual(last_pitch, pitch)
                for a, b in zip(poses, poses[1:]):
                    self.assertLessEqual(math.dist(a[0], b[0]), 0.30 + 1e-9)
                    self.assertLessEqual(abs((b[1] - a[1] + 180) % 360 - 180), 30 + 1e-9)
                self.assertGreaterEqual(true_returns(poses), 1)
        for seed in range(12100, 12103):
            poses = frame_poses(layout_definition(f"random-{seed}"), "walking")
            self.assertEqual(true_returns(poses), 0)


class TwinHomesTest(unittest.TestCase):
    def test_rooms_look_the_same_but_are_never_a_true_return(self):
        for seed in range(12000, 12003):
            with self.subTest(seed=seed):
                layout = f"twins-{seed}"
                d = layout_definition(layout)
                w = d["period_m"]
                route = [(x, z) for x, _, z in d["route_xyz_m"]]
                plan = plan_report(
                    d["walls_xz_m"], d["doors_xz_m"], route, d["walls_xz_m"], d["doors_xz_m"]
                )
                self.assertEqual(plan["path_crossing_walls"], 0)
                self.assertEqual(plan["doors"]["matched"], 2)
                poses = frame_poses(d, "walking")
                self.assertEqual(true_returns(poses), 0)
                self.assertGreaterEqual(true_returns(poses, w), 1)
                x, y, z = d["route_xyz_m"][2]
                for light in ("directional", "gradient"):
                    for yaw in (45, 135, 225, 315):
                        left, right = (
                            render(
                                (x + shift, y, z),
                                yaw,
                                32,
                                24,
                                True,
                                True,
                                1,
                                layout=layout,
                                texture="material",
                                illumination=light,
                            )
                            for shift in (0, w)
                        )
                        near = [abs(a - b) <= 2 for a, b in zip(left["depth"], right["depth"])]
                        same = [abs(a - b) <= 2 for a, b in zip(left["rgb"], right["rgb"])]
                        # A ray through the open door may leave the repeated half.
                        self.assertGreater(sum(near) / len(near), 0.95)
                        self.assertGreater(sum(same) / len(same), 0.95)

    def test_written_twin_and_revisit_fixtures_validate(self):
        for layout, camera in (("twins-12000", "walking"), ("random-11000", "walking-revisit")):
            with tempfile.TemporaryDirectory() as temp:
                path = Path(temp) / "home"
                write_fixture(path, 8, 8, layout=layout, camera=camera)
                manifest = json.loads((path / "fixture.json").read_text())
                validate_geometry(manifest)
                for key, value in (
                    ("elapsed_ns", 0),
                    ("elapsed_ns", 99_999_999_999),
                    ("id", 1234),
                    ("pose_id", 1234),
                    ("intrinsics", {"fx": 1}),
                ):
                    broken = copy.deepcopy(manifest)
                    broken["frames"][-1][key] = value
                    with self.subTest(layout=layout, key=key), self.assertRaises(ValueError):
                        validate_geometry(broken)
                manifest["route_xyz_m"].pop()
                with self.assertRaises(ValueError):
                    validate_geometry(manifest)


class RandomHomesTest(unittest.TestCase):
    def test_predeclared_balanced_disjoint_split(self):
        manifest = split_manifest()
        self.assertEqual(len(manifest["development"]), 6)
        self.assertEqual(len(manifest["heldout"]), 6)
        self.assertFalse(set(DEVELOPMENT_SEEDS) & set(HELDOUT_SEEDS))
        for group in ("development", "heldout"):
            for topology in TOPOLOGIES:
                self.assertEqual(sum(row["topology"] == topology for row in manifest[group]), 2)
        self.assertEqual(random_definition(999)["split"], "custom")
        self.assertEqual(random_definition(11000), random_definition(11000))
        self.assertNotEqual(random_definition(11000), random_definition(11003))

    def test_all_fixed_seeds_structurally_valid_no_model_evaluation(self):
        # Structural smoke only. No reconstruction scores or learned predictions
        # on held-out seeds are inspected during fixture definition.
        for seed in DEVELOPMENT_SEEDS + HELDOUT_SEEDS:
            with self.subTest(seed=seed):
                layout = f"random-{seed}"
                d = layout_definition(layout)
                route = [(x, z) for x, _, z in d["route_xyz_m"]]
                plan = plan_report(
                    d["walls_xz_m"], d["doors_xz_m"], route, d["walls_xz_m"], d["doors_xz_m"]
                )
                self.assertEqual(plan["path_crossing_walls"], 0)
                self.assertEqual(plan["doors"]["matched"], 2)
                self.assertTrue(
                    all(not item["any_crossing"] for item in plan["opening_obstruction"])
                )
                for lo, hi in d["furniture"]:
                    center = ((lo[0] + hi[0]) / 2, (lo[2] + hi[2]) / 2)
                    self.assertGreater(
                        min(pt_distance(center, a, b) for a, b in zip(route, route[1:])), 0.35
                    )
                    for x, z in route:
                        self.assertFalse(lo[0] <= x <= hi[0] and lo[2] <= z <= hi[2])
                for i, position in enumerate(d["route_xyz_m"]):
                    for j, (yaw, pitch) in enumerate(d["views"]):
                        f = render(
                            position,
                            yaw,
                            12,
                            8,
                            True,
                            False,
                            d["seed"] + 4 * i + j,
                            pitch=pitch,
                            layout=layout,
                        )
                        self.assertTrue(all(z > 0 for z in f["depth"]))
                        self.assertTrue(all(0 < label <= 255 for label in f["labels"]))

    def test_lighting_changes_only_appearance_not_measured_input(self):
        d = layout_definition("random-11002")
        position = d["route_xyz_m"][0]
        yaw, pitch = d["views"][0]
        a = render(
            position, yaw, 24, 16, False, False, d["seed"], pitch=pitch, layout="random-11002"
        )
        b = render(
            position,
            yaw,
            24,
            16,
            False,
            False,
            d["seed"],
            pitch=pitch,
            layout="random-11002",
            flat=True,
        )
        self.assertNotEqual(a["rgb"], b["rgb"])
        for key in ("depth", "normals", "labels", "sparse", "confidence", "camera_to_anchor"):
            self.assertEqual(a[key], b[key])

    def test_random_manifest_reproducibility_and_scoring_refuses_mismatch(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "random"
            first = write_fixture(path, 8, 8, layout="random-11000")
            actual = json.loads((path / "fixture.json").read_text())
            self.assertEqual(
                validate_geometry(actual), ("random-11000", first["partition_thickness_m"])
            )
            self.assertEqual(first["split"], "development")
            self.assertEqual(len(first["frames"]), 28)
            self.assertEqual(report(path, [], [0.1])["layout"], "random-11000")
            actual["appearance_seed"] += 1
            (path / "fixture.json").write_text(json.dumps(actual))
            with self.assertRaisesRegex(ValueError, "geometry"):
                report(path, [], [0.1])

    def test_sampling_profiles_preserve_truth_and_only_measure_edges(self):
        d = layout_definition("random-11000")
        position = d["route_xyz_m"][0]
        yaw, pitch = d["views"][0]
        args = (position, yaw, 48, 32, True, False, d["seed"])
        distributed = render(*args, pitch=pitch, layout="random-11000")
        edge = render(*args, pitch=pitch, layout="random-11000", sampling="edges")
        clustered = render(*args, pitch=pitch, layout="random-11000", sampling="clustered")
        _, near = rgb_edge_mask(distributed["rgb"], 48, 32)
        for variant in (edge, clustered):
            for key in (
                "rgb",
                "depth",
                "normals",
                "labels",
                "camera_to_anchor",
                "anchor_to_camera",
            ):
                self.assertEqual(variant[key], distributed[key])
            self.assertEqual(variant["measurement_target"], distributed["measurement_target"])
            self.assertLessEqual(variant["measurement_retained"], variant["measurement_target"])
            self.assertTrue(all(near[i] for i, v in enumerate(variant["sparse"]) if v))
            self.assertEqual(
                sum(bool(x) for x in variant["confidence"]), variant["measurement_retained"]
            )
            for i, v in enumerate(variant["sparse"]):
                if v and distributed["sparse"][i]:
                    self.assertEqual(v, distributed["sparse"][i])
        self.assertGreater(edge["measurement_retained"], 0)
        self.assertLessEqual(clustered["measurement_retained"], edge["measurement_retained"])

    def test_featureless_image_keeps_unknown_rather_than_fill_quota(self):
        rgb = bytes([128] * 8 * 8 * 3)
        samples, confidence = concentrated_samples(rgb, [1000] * 64, 8, 8, 10, 7, "edges")
        self.assertEqual(samples, [0] * 64)
        self.assertEqual(confidence, bytes(64))
        samples, confidence = concentrated_samples(rgb, [1000] * 64, 8, 8, 10, 7, "clustered")
        self.assertEqual(samples, [0] * 64)

    def test_gradient_varies_within_wall_without_changing_geometry(self):
        layout = "random-11000"
        d = layout_definition(layout)
        position = d["route_xyz_m"][0]
        yaw, pitch = d["views"][0]
        a = render(position, yaw, 48, 32, False, False, d["seed"], pitch=pitch, layout=layout)
        b = render(
            position,
            yaw,
            48,
            32,
            False,
            False,
            d["seed"],
            pitch=pitch,
            layout=layout,
            illumination="gradient",
        )
        self.assertNotEqual(a["rgb"], b["rgb"])
        for key in ("depth", "normals", "labels", "sparse", "confidence", "camera_to_anchor"):
            self.assertEqual(a[key], b[key])
        self.assertTrue(
            any(
                len({b["rgb"][i * 3 : i * 3 + 3] for i, v in enumerate(b["labels"]) if v == label})
                > 1
                for label in range(1, len(d["walls_xz_m"]) + 1)
            )
        )
        with self.assertRaisesRegex(ValueError, "non-flat"):
            render(
                position,
                yaw,
                8,
                8,
                False,
                False,
                d["seed"],
                layout=layout,
                flat=True,
                illumination="gradient",
            )

    def test_walking_profiles_translate_along_safe_polyline(self):
        for seed in DEVELOPMENT_SEEDS:
            layout = f"random-{seed}"
            definition = layout_definition(layout)
            frames = frame_poses(definition, "walking")
            positions = [p for p, _, _ in frames]
            self.assertEqual(positions[0], definition["route_xyz_m"][0])
            self.assertEqual(positions[-1], definition["route_xyz_m"][-1])
            self.assertTrue(all(p in positions for p in definition["route_xyz_m"]))
            self.assertGreater(len(positions), len(definition["route_xyz_m"]))
            surfaces = scene(True, layout=layout)
            self.assertTrue(
                all(
                    abs((y2 - y1 + 180) % 360 - 180) <= 30.0000001
                    for (_, y1, _), (_, y2, _) in zip(frames, frames[1:])
                )
            )
            for a, b in zip(positions, positions[1:]):
                self.assertGreater(math.dist(a, b), 0)
                self.assertLessEqual(math.dist(a, b), 0.30000001)
                hit = trace(surfaces, a, tuple(y - x for x, y in zip(a, b)))
                self.assertTrue(hit is None or hit[0] > 1, (seed, a, b, hit))
            for i, (p, yaw, pitch) in enumerate(frames):
                f = render(
                    p,
                    yaw,
                    12,
                    8,
                    True,
                    True,
                    definition["seed"] + i,
                    pitch=pitch,
                    layout=layout,
                    texture="material",
                )
                self.assertTrue(all(z > 0 for z in f["depth"]), (seed, i))

    def test_material_appearance_independent_of_noise_and_geometry(self):
        layout = "random-11000"
        d = layout_definition(layout)
        p, yaw, pitch = frame_poses(d, "walking")[3]
        args = (p, yaw, 40, 28, True, True, d["seed"])
        a = render(*args, pitch=pitch, layout=layout)
        b = render(*args, pitch=pitch, layout=layout, texture="material")
        self.assertNotEqual(a["rgb"], b["rgb"])
        for key in (
            "depth",
            "normals",
            "labels",
            "sparse",
            "confidence",
            "camera_to_anchor",
            "anchor_to_camera",
        ):
            self.assertEqual(a[key], b[key])
        self.assertEqual(
            b["rgb"],
            render(
                p,
                yaw,
                40,
                28,
                True,
                True,
                d["seed"] + 1,
                pitch=pitch,
                layout=layout,
                texture="material",
            )["rgb"],
        )
        floor = next(s for s in scene(True, layout=layout) if s.role == "floor")
        point = tuple((a + b) / 2 for a, b in zip(floor.lo, floor.hi))
        self.assertNotEqual(
            material_shade(point, floor, d["appearance_seed"]),
            material_shade(point, floor, d["appearance_seed"] + 1),
        )

    def test_walking_manifest_validation_and_determinism(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "a"
            copy = Path(temp) / "b"
            args = dict(
                width=8,
                height=8,
                layout="random-11002",
                textured=True,
                camera="walking",
                texture="material",
            )
            write_fixture(path, **args)
            write_fixture(copy, **args)
            actual = json.loads((path / "fixture.json").read_text())
            validate_geometry(actual)
            condition = fixture_condition(actual)
            self.assertEqual(condition["camera_profile"], "walking")
            self.assertEqual(condition["texture_profile"], "material")
            for f in path.iterdir():
                self.assertEqual(f.read_bytes(), (copy / f.name).read_bytes())
            actual["frames"][1]["position_xyz_m"][0] += 0.01
            with self.assertRaisesRegex(ValueError, "pose definition mismatch"):
                validate_geometry(actual)
            with self.assertRaisesRegex(ValueError, "requires --textured"):
                write_fixture(Path(temp) / "bad", texture="material")

    def test_bad_random_id(self):
        for name in ("random--1", "random-001", "random-2147483648", "random-foo"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                layout_definition(name)


if __name__ == "__main__":
    unittest.main()
