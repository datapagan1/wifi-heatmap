import csv
import importlib.util
import json
import math
import shutil
import struct
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.capture.reader import (
    DEPTH_FIELDS,
    POSE_FIELDS,
    TRANSFORM,
    VIDEO_CLIP_FIELDS,
    VIDEO_FIELDS,
)
from tools.capture.rgb_replay import TIME_BASE
from tools.capture.source import digest, signature
from tools.reconstruction import learned_recording as learned
from tools.reconstruction.artifact import verify_manifest
from tools.reconstruction.recording import reconstruct as measured

FIXTURE = Path(__file__).parents[1] / "fixtures" / "capture-v1"
CAMERA = dict(fx=60.0, fy=62.0, cx=70.0, cy=40.0)


def quaternion(r):
    """x, y, z, w of a proper rotation, by the largest component."""
    traces = [r[i][i] * 2 - sum(r[j][j] for j in range(3)) for i in range(3)]
    traces.append(sum(r[j][j] for j in range(3)))
    k = max(range(4), key=traces.__getitem__)
    q = [0.0] * 4
    q[k] = math.sqrt(1 + traces[k])
    if k == 3:
        q[:3] = [
            (r[(i + 2) % 3][(i + 1) % 3] - r[(i + 1) % 3][(i + 2) % 3]) / q[3] for i in range(3)
        ]
    else:
        i, j = (k + 1) % 3, (k + 2) % 3
        q[i], q[j] = (r[i][k] + r[k][i]) / q[k], (r[j][k] + r[k][j]) / q[k]
        q[3] = (r[j][i] - r[i][j]) / q[k]
    return [v / 2 for v in q]


def write_recording(run, images, poses, camera, rotation=0, options=None):
    """A recording in the app's format whose video shows `images` from OpenCV `poses`."""
    import av

    shutil.copytree(FIXTURE, run)
    height, width = images[0].shape[:2]
    encoder = av.CodecContext.create("libx264", "w")
    encoder.width, encoder.height, encoder.pix_fmt = width, height, "yuv420p"
    encoder.time_base, encoder.framerate = TIME_BASE, 5
    encoder.options = {"bf": "0", "crf": "4", "threads": "1", **(options or {})}
    units = []
    for i, image in enumerate(images):
        frame = av.VideoFrame.from_ndarray(image, format="rgb24")
        frame.pts, frame.time_base = i * 200_000, TIME_BASE
        units += encoder.encode(frame)
    units += encoder.encode(None)
    first = bytes(units[0])
    starts = [i for i in range(len(first) - 3) if first[i : i + 3] == b"\0\0\1"]
    cut = next(i for i in starts if first[i + 3] & 31 not in (7, 8))
    cut -= first[cut - 1] == 0
    (run / "video_config.bin").write_bytes(first[:cut])
    clip = dict(
        id=0,
        elapsed_ns=135,
        segment=0,
        codec="H264",
        width=width,
        height=height,
        rotation_degrees=rotation,
        offset=0,
        bytes=cut,
    )
    with (run / "video_clips.csv").open("w", newline="") as out:
        writer = csv.DictWriter(out, VIDEO_CLIP_FIELDS, lineterminator="\n")
        writer.writeheader()
        writer.writerow(clip)
    with (run / "poses.csv").open(newline="") as stream:
        base = next(csv.DictReader(stream))
    axes = ("qx", "qy", "qz", "qw")
    anchor = dict(zip(["anchor_" + n for n in ("x", "y", "z", *axes)], (0, 0, 0, 0, 0, 0, 1)))
    with (run / "poses.csv").open("a", newline="") as out:
        writer = csv.DictWriter(out, POSE_FIELDS, lineterminator="\n")
        for i, pose in enumerate(poses):
            # ARCore cameras look backwards with Y up.
            turn = [[float(row[0]), -float(row[1]), -float(row[2])] for row in pose[:3]]
            place = dict(zip("xyz", (float(row[3]) for row in pose[:3])))
            times = dict(id=i + 2, elapsed_ns=200 + i, frame_ns=60 + i)
            writer.writerow(
                {**base, **anchor, **times, **place, **dict(zip(axes, quaternion(turn)))}
            )
    with (
        (run / "video.csv").open("w", newline="") as index,
        (run / "video.bin").open("wb") as payload,
    ):
        writer = csv.DictWriter(index, VIDEO_FIELDS, lineterminator="\n")
        writer.writeheader()
        for i, unit in enumerate(units):
            data = bytes(unit)[cut if i == 0 else 0 :]
            writer.writerow(
                dict(
                    id=i,
                    clip_id=0,
                    elapsed_ns=200 + i,
                    frame_ns=60 + i,
                    segment=0,
                    pose_id=i + 2,
                    pts_us=i * 200_000,
                    key_frame="true" if unit.is_keyframe else "false",
                    **camera,
                    offset=payload.tell(),
                    bytes=len(data),
                )
            )
            payload.write(data)
    marker = run / "complete.json"
    final = json.loads(marker.read_text())
    final.update(
        video_count=len(units), pose_count=len(poses) + 2, end_elapsed_ns=10_000, dropped_poses=0
    )
    marker.write_text(json.dumps(final))


def add_depth_pair(run):
    # Both depth rasters share the first video pose. A distinct smoothed plane
    # makes an accidental fallback visible. No real model or camera is involved.
    with (run / "depth.csv").open(newline="") as stream:
        frame = next(csv.DictReader(stream))
    frame.update(
        pose_id=2,
        elapsed_ns=200,
        frame_ns=60,
        depth_ns=59,
        width=32,
        height=32,
        fx=16,
        fy=16,
        cx=15.5,
        cy=15.5,
        depth_bytes=2048,
        confidence_bytes=1024,
    )
    with (run / "depth.csv").open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=DEPTH_FIELDS, lineterminator="\n")
        writer.writeheader()
        writer.writerow(frame)
        writer.writerow(dict(frame, id=1, kind="SMOOTHED", offset=3072, confidence_bytes=0))
    (run / "depth.bin").write_bytes(
        struct.pack("<H", 2000) * 1024 + bytes([255]) * 1024 + struct.pack("<H", 1800) * 1024
    )
    marker = run / "complete.json"
    marker.write_text(json.dumps(dict(json.loads(marker.read_text()), depth_count=2)))


class MovementTest(unittest.TestCase):
    def entry(self, x, turn=0):
        c, s = math.cos(math.radians(turn)), math.sin(math.radians(turn))
        return dict(camera_to_anchor=[[c, 0, s, x], [0, 1, 0, 0], [-s, 0, c, 0], [0, 0, 0, 1]])

    def test_keeps_first_and_enough_movement_or_turn(self):
        choose = learned.by_movement()
        steps = [(0, 0), (0.1, 0), (0.19, 14), (0.21, 0), (0.3, 14), (0.3, 16), (0.3, 16)]
        kept = [choose(self.entry(*step)) for step in steps]
        self.assertEqual(kept, [True, False, False, True, False, True, False])


class NetworkFilesTest(unittest.TestCase):
    def test_other_files_are_refused(self):
        for size, parts in learned.NETWORKS.items():
            with tempfile.TemporaryDirectory() as folder:
                for name, _, _ in parts.values():
                    (Path(folder) / name).write_bytes(b"other")
                with self.assertRaisesRegex(ValueError, "not the expected network file"):
                    learned.network_files(folder, size)


@unittest.skipUnless(importlib.util.find_spec("numpy"), "Optional NumPy required")
class GeometryTest(unittest.TestCase):
    def test_turned_pictures_show_the_same_point_in_the_same_pixel(self):
        import numpy as np

        point = np.array([0.4, -0.2, -2.0, 1.0])
        pose = np.diag([1.0, -1.0, -1.0, 1.0])
        pose[:3, 3] = (0.1, 0.2, 0.3)

        def pixel(camera, pose):
            x, y, z, _ = np.linalg.inv(pose) @ point
            return camera["fx"] * x / z + camera["cx"], camera["fy"] * y / z + camera["cy"]

        u, v = pixel(CAMERA, pose)
        image = np.zeros((90, 130), int)
        image[round(v), round(u)] = 1
        shapes = {0: (90, 130), 90: (130, 90), 180: (90, 130), 270: (130, 90)}
        # Where the coded top left corner ends up when turned clockwise.
        corners = {0: (0, 0), 90: (0, 89), 180: (89, 129), 270: (129, 0)}
        for degrees, shape in shapes.items():
            turned, camera, turned_pose = learned.upright(image, CAMERA, pose, degrees)
            self.assertEqual(turned.shape, shape)
            u, v = pixel(camera, turned_pose)
            self.assertEqual(turned[round(v), round(u)], 1)
            self.assertAlmostEqual(np.linalg.det(turned_pose[:3, :3]), 1)
            self.assertEqual(turned_pose[:3, 3].tolist(), [0.1, 0.2, 0.3])
            marked = np.zeros((90, 130), int)
            marked[0, 0] = 1
            corner = learned.upright(marked, CAMERA, pose, degrees)[0]
            self.assertEqual(tuple(np.argwhere(corner)[0]), corners[degrees])

    def test_path_size(self):
        import numpy as np

        metric = np.random.default_rng(1).normal(size=(9, 3))
        turn = learned.upright(np.zeros((2, 2)), CAMERA, np.eye(4), 90)[2][:3, :3]
        ratio, left = learned.path_fit(2.5 * metric @ turn + 7, metric)
        self.assertAlmostEqual(ratio, 2.5)
        self.assertLess(left, 1e-6)
        flat = metric * (1, 0, 1)
        self.assertAlmostEqual(learned.path_fit(0.5 * flat, flat)[0], 0.5)
        # 0.1 m across a straight 8 m path stays visible in metres, whatever the size.
        line, off = np.zeros((9, 3)), np.zeros((9, 3))
        line[:, 0], off[:, 1] = range(9), 0.1 * (-1.0) ** np.arange(9)
        self.assertAlmostEqual(learned.path_fit(0.2 * (line + off), line)[1], 0.1, 2)
        self.assertEqual(learned.path_fit(0 * line, line)[1], math.inf)


@unittest.skipUnless(
    importlib.util.find_spec("numpy") and importlib.util.find_spec("av"),
    "Optional NumPy and PyAV required",
)
class LearnedRecordingTest(unittest.TestCase):
    def setUp(self):
        import numpy as np

        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.run, self.output = self.root / "recording", self.root / "result"
        y, x = np.mgrid[0:90, 0:160]
        self.images = [
            np.stack([x + 8 * i, 2 * y, 255 - x], -1).clip(0, 255).astype(np.uint8)
            for i in range(6)
        ]
        # Looking along -Z, 1.5 m up, 0.1 m apart.
        self.poses = [np.diag([1.0, -1, -1, 1]) for _ in range(6)]
        for i, pose in enumerate(self.poses):
            pose[:3, 3] = (i * 0.1 + 1e-6 * i, 1.5, 0)

    def reconstruct(self, network=None):
        """A flat wall 2 m ahead stands in for the network."""
        import numpy as np

        def wall(files, images, cameras, poses, stretches, window, overlap):
            self.seen = images, cameras, poses
            self.stretches = stretches
            return np.full((len(images), *images[0].shape[:2]), 2.0), dict(ratio=1.0)

        with (
            patch.object(learned, "network_files", lambda folder, size: {}),
            patch.object(learned, "learned_depth", network or wall),
            patch.object(learned, "runtime", dict),
        ):
            return learned.reconstruct(self.run, self.output, "unused", clip=0, floor_y=0)

    def test_recording_to_wall_candidate(self):
        import numpy as np

        write_recording(self.run, self.images, self.poses, CAMERA)
        before = signature(self.run)
        result = self.reconstruct()
        self.assertEqual(signature(self.run), before)
        self.assertEqual((result["pictures"], result["partial_reasons"]), (3, []))
        images, cameras, poses = self.seen
        for image, i in zip(images, (0, 2, 4)):
            expected = learned.fitted(self.images[i], CAMERA)[0]
            self.assertLess(np.abs(image.astype(int) - expected).mean(), 3)
        # 160 x 90 loses 15 columns on each side.
        self.assertAlmostEqual(cameras[0]["cx"], (70.5 - 15) * 364 / 130 - 0.5)
        np.testing.assert_allclose(poses, [self.poses[i] for i in (0, 2, 4)], atol=1e-9)
        plan = json.loads((self.output / "plan.json").read_text())
        self.assertTrue(plan["walls_xz_m"])
        self.assertTrue(all(abs(z + 2) < 0.06 for wall in plan["walls_xz_m"] for _, z in wall))
        manifest = json.loads((self.output / "reconstruction.json").read_text())
        self.assertEqual(manifest["source"]["declared_inputs"], ["poses", "video"])
        self.assertEqual(manifest["artifacts"][0]["evidence"], "learned_assisted")
        settings = manifest["result"]["settings"]
        self.assertEqual(settings["picture_ids"], [0, 2, 4])
        self.assertEqual(settings["rgb_replay"]["not_chosen"], 3)
        verify_manifest(self.run, self.output)
        with self.assertRaises(FileExistsError):
            self.reconstruct()

    def test_same_segment_measured_and_stubbed_video_candidates(self):
        write_recording(self.run, self.images, self.poses, CAMERA)
        add_depth_pair(self.run)
        for recovered in (False, True):
            root = self.root / ("recovered" if recovered else "complete")
            root.mkdir()
            if recovered:
                self.run = shutil.copytree(self.run, root / "interrupted")
                (self.run / "complete.json").unlink()
            before = {name: digest(self.run / name) for name in signature(self.run)}
            self.output = root / "video"
            self.reconstruct()
            for kind in ("RAW", "SMOOTHED"):
                measured(
                    self.run,
                    root / kind,
                    segment=0,
                    kind=kind,
                    bounds=(-1, 0, -2.5, 1, 2, -1.5),
                    floor_y=0,
                    voxel=0.1,
                    truncation=0.25,
                    min_weight=0.5,
                )

            for name, stream, evidence, z in (
                ("RAW", "raw_depth", "measured", -2),
                ("SMOOTHED", "smoothed_depth", "measured", -1.8),
                ("video", "video", "learned_assisted", -2),
            ):
                output = root / name
                result = verify_manifest(self.run, output)
                self.assertEqual(result["status"], "partial" if recovered else "complete")
                manifest = json.loads((output / "reconstruction.json").read_text())
                source = manifest["source"]
                self.assertEqual(source["segment"], 0)
                self.assertEqual(source["declared_inputs"], ["poses", stream])
                self.assertEqual(manifest["artifacts"][0]["evidence"], evidence)
                self.assertEqual(source["files"], before)
                plan = json.loads((output / "plan.json").read_text())
                self.assertTrue(plan["walls_xz_m"])
                for wall in plan["walls_xz_m"]:
                    for _, depth in wall:
                        self.assertAlmostEqual(depth, z, delta=0.06)

    def test_tilted_axes_are_refused_before_decoding(self):
        write_recording(self.run, self.images, self.poses, CAMERA)
        with (self.run / "poses.csv").open(newline="") as stream:
            poses = list(csv.DictReader(stream))
        poses[-1].update(anchor_qz=math.sqrt(0.5), anchor_qw=math.sqrt(0.5))
        poses[-1].update(frame_ns=poses[-2]["frame_ns"])
        with (self.run / "poses.csv").open("w", newline="") as out:
            writer = csv.DictWriter(out, POSE_FIELDS, lineterminator="\n")
            writer.writeheader()
            writer.writerows(poses)
        with patch.object(learned, "decode_rgb") as decode:
            with self.assertRaisesRegex(ValueError, "tilted"):
                self.reconstruct()
        decode.assert_not_called()
        self.assertFalse(self.output.exists())

    def test_recovered_recording_is_partial(self):
        write_recording(self.run, self.images, self.poses, CAMERA)
        (self.run / "complete.json").unlink()
        result = self.reconstruct()
        self.assertEqual(
            (result["status"], result["partial_reasons"]), ("partial", ["recovered_recording"])
        )

    def test_upright_video_uses_the_upright_network(self):
        import numpy as np

        # The phone is turned, so its picture is coded sideways.
        write_recording(self.run, self.images, self.poses, CAMERA, rotation=90)
        self.assertEqual(self.reconstruct()["pictures"], 3)
        images, cameras, poses = self.seen
        self.assertEqual({image.shape for image in images}, {(*learned.UPRIGHT, 3)})
        turned = learned.upright(self.images[0], CAMERA, self.poses[0], 90)
        expected, camera = learned.fitted(*turned[:2])
        self.assertLess(np.abs(images[0].astype(int) - expected).mean(), 3)
        self.assertEqual(cameras[0], camera)
        np.testing.assert_allclose(poses[0], turned[2], atol=1e-9)
        settings = json.loads((self.output / "reconstruction.json").read_text())["result"][
            "settings"
        ]
        self.assertEqual(settings["network_size"], [252, 364])
        self.assertEqual(
            settings["network_sha256"]["back"], learned.NETWORKS[learned.UPRIGHT]["back"][2]
        )

    def test_no_candidate_crosses_the_walked_path(self):
        write_recording(self.run, self.images, self.poses, CAMERA)
        across, beside = ((0.25, -1), (0.25, 1)), ((0, -2), (0.5, -2))
        with patch.object(learned, "observed_walls", lambda frames, floor: [across, beside]):
            result = self.reconstruct()
        self.assertEqual(result["wall_candidates"], 1)
        plan = json.loads((self.output / "plan.json").read_text())
        self.assertEqual(plan["walls_xz_m"], [[list(p) for p in beside]])
        settings = json.loads((self.output / "reconstruction.json").read_text())["result"][
            "settings"
        ]
        self.assertEqual(settings["walls_crossing_route_rejected"], 1)
        self.assertEqual(settings["route_edges"], 5)

    def windows(self, distances, stretches=None):
        """A network whose every call has another size. Pictures are 1 m apart, walls 2 m away."""
        import numpy as np

        sizes = iter((1.0, 2.0, 0.5))

        def network(files, images, cameras, poses):
            size = next(sizes)
            depth = np.full((len(images), *learned.SIZE), 2.0 * size)
            return depth, poses[:, :3, 3] * size

        poses = np.stack([np.eye(4)] * len(distances))
        poses[:, 0, 3] = distances
        images = [np.zeros((*learned.SIZE, 3), np.uint8)] * len(distances)
        with patch.object(learned, "network_depth", network):
            return learned.learned_depth(
                {},
                images,
                [CAMERA] * len(distances),
                poses,
                stretches or [0] * len(distances),
                6,
                2,
            )

    def test_no_window_reaches_across_lost_tracking(self):
        depth, report = self.windows(range(8), [0] * 4 + [1] * 3 + [2])
        self.assertEqual(
            [(w["first"], w["last"]) for w in report["windows"]], [(0, 3), (4, 6), (7, 7)]
        )
        self.assertEqual(report["links"], [])
        self.assertTrue(all(abs(d - 2).max() < 1e-9 for d in depth[:7]))
        self.assertIsNone(depth[7])  # one picture alone never reaches the network

    def test_only_broken_sizes_are_refused(self):
        with (
            patch.object(learned, "path_fit", lambda *_: (1e8, 0)),
            self.assertRaisesRegex(ValueError, "no size for depth"),
        ):
            self.windows(range(8))

    def test_a_short_walk_needs_less_movement_than_one_of_several_windows(self):
        self.assertAlmostEqual(self.windows([0, 0.2, 0.4])[0][0].max(), 2)
        with self.assertRaisesRegex(ValueError, "moved too little"):
            self.windows([0, 0.2, 0.4] * 2, [0] * 3 + [1] * 3)
        with self.assertRaisesRegex(ValueError, "moved too little"):
            self.windows([0])

    def test_lost_tracking_in_a_clip_parts_its_pictures(self):
        write_recording(self.run, self.images, self.poses, CAMERA)
        self.assertEqual(self.reconstruct()["pictures"], 3)
        self.assertEqual(len(set(self.stretches)), 1)
        shutil.rmtree(self.run)
        shutil.rmtree(self.output)
        # Pictures 0, 2 and 4 are used. Tracking is lost only at the unused picture 3.
        write_recording(self.run, self.images, self.poses, CAMERA)
        with (self.run / "poses.csv").open(newline="") as stream:
            poses = list(csv.DictReader(stream))
        poses[-3].update(
            {key: "" for t in TRANSFORM for key in (t, f"anchor_{t}")}, tracking="PAUSED"
        )
        with (self.run / "poses.csv").open("w", newline="") as out:
            writer = csv.DictWriter(out, POSE_FIELDS, lineterminator="\n")
            writer.writeheader()
            writer.writerows(poses)
        with (self.run / "video.csv").open(newline="") as stream:
            video = list(csv.DictReader(stream))
        video[3]["pose_id"] = ""
        with (self.run / "video.csv").open("w", newline="") as out:
            writer = csv.DictWriter(out, VIDEO_FIELDS, lineterminator="\n")
            writer.writeheader()
            writer.writerows(video)
        self.reconstruct()
        self.assertEqual([s == self.stretches[0] for s in self.stretches], [True, True, False])

    def test_a_long_clip_gets_one_size(self):
        depth, report = self.windows(range(14))
        self.assertTrue(all(abs(d - 2).max() < 1e-9 for d in depth))
        self.assertTrue(all(abs(k["left_over"]) < 1e-9 for k in report["links"]))

    def test_turning_on_the_spot_borrows_the_size(self):
        depth, report = self.windows([*range(5), *[4] * 9])
        self.assertEqual(
            [w["path_log_size"] is None for w in report["windows"]], [False, True, True]
        )
        self.assertTrue(all(abs(d - 2).max() < 1e-9 for d in depth))
        with self.assertRaisesRegex(ValueError, "moved too little"):
            self.windows([0] * 14)

    def test_pictures_without_a_size_make_the_result_partial(self):
        import numpy as np

        def half(files, images, cameras, poses, stretches, window, overlap):
            return [np.full((*learned.SIZE,), 2.0), None, None], {}

        write_recording(self.run, self.images, self.poses, CAMERA)
        self.assertIn("pictures_without_size", self.reconstruct(half)["partial_reasons"])

    def test_any_change_of_the_recording_during_decoding_is_refused(self):
        write_recording(self.run, self.images, self.poses, CAMERA)
        original = learned.decode_rgb

        def decode(*args):
            report = original(*args)
            wifi = self.run / "wifi.csv"
            changed = wifi.read_text().replace("-60", "-61").replace("-55", "-56")
            self.assertNotEqual(changed, wifi.read_text())
            wifi.write_text(changed)
            return report

        with (
            patch.object(learned, "decode_rgb", decode),
            self.assertRaisesRegex(ValueError, "changed"),
        ):
            self.reconstruct()
        self.assertFalse(self.output.exists())

    def test_result_inside_the_recording_is_refused(self):
        write_recording(self.run, self.images, self.poses, CAMERA)
        self.output = self.run / "result"
        with self.assertRaisesRegex(ValueError, "outside"):
            self.reconstruct()
        self.assertFalse(self.output.exists())

    def test_refusals_leave_nothing_behind(self):
        import numpy as np

        def changes_source(files, images, cameras, poses, stretches, window, overlap):
            with (self.run / "video.bin").open("ab") as stream:
                stream.write(b"x")
            return np.full((len(images), *learned.SIZE), 2.0), dict(ratio=1.0)

        write_recording(self.run, self.images, self.poses, dict.fromkeys(CAMERA, ""))
        with self.assertRaisesRegex(ValueError, "No eligible"):
            self.reconstruct()
        shutil.rmtree(self.run)
        write_recording(self.run, self.images, self.poses, CAMERA)
        with self.assertRaises(ValueError):
            self.reconstruct(changes_source)
        self.assertFalse(self.output.exists())


if __name__ == "__main__":
    unittest.main()
