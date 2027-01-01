import csv
import errno
import hashlib
import json
import math
import shutil
import struct
import tempfile
import unittest
import zipfile
from concurrent.futures import CancelledError
from pathlib import Path
from unittest.mock import patch

from tools.capture.reader import DEPTH_FIELDS, POSE_FIELDS
from tools.evaluation.surface_score import read_ply
from tools.reconstruction.artifact import verify_manifest
from tools.reconstruction.recording import observed_route_edges, reconstruct
from tools.reconstruction.wall_proposals import proposals

FIXTURE = Path(__file__).parents[1] / "fixtures" / "capture-v1"


def write_rows(path, fields, records):
    with path.open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=fields, lineterminator="\n")
        writer.writeheader()
        writer.writerows(records)


class ReconstructRecordingTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.source = self.root / "capture"
        shutil.copytree(FIXTURE, self.source)
        self.output = self.root / "result"

    def snapshot(self):
        return {
            p.name: hashlib.sha256(p.read_bytes()).hexdigest()
            for p in self.source.iterdir()
            if p.is_file()
        }

    def planar_capture(self):
        # Extend the published synthetic capture to a fully observed vertical face.
        with (self.source / "depth.csv").open(newline="") as stream:
            depth = next(csv.DictReader(stream))
        w, h = 32, 32
        depth.update(
            width=w,
            height=h,
            fx=16,
            fy=16,
            cx=15.5,
            cy=15.5,
            depth_bytes=2 * w * h,
            confidence_bytes=w * h,
        )
        (self.source / "depth.bin").write_bytes(
            struct.pack(f"<{w * h}H", *([2000] * (w * h))) + bytes([255]) * w * h
        )
        write_rows(self.source / "depth.csv", DEPTH_FIELDS, [depth])
        with (self.source / "poses.csv").open(newline="") as stream:
            poses = list(csv.DictReader(stream))
        poses[0].update(y=3.5)  # 1.5 m above unchanged anchor, facing -Z.
        poses[1] = dict(poses[0], id=1, elapsed_ns=130, frame_ns=51, x=1.1)
        write_rows(self.source / "poses.csv", POSE_FIELDS, poses)
        marker = self.source / "complete.json"
        data = json.loads(marker.read_text())
        data["dropped_poses"] = 0
        marker.write_text(json.dumps(data))

    def run_pipeline(self, **kwargs):
        options = dict(
            segment=0,
            kind="RAW",
            bounds=(-1, 0, -2.5, 1, 2, -1.5),
            floor_y=0,
            voxel=0.1,
            truncation=0.25,
            min_weight=0.5,
        )
        options.update(kwargs)
        return reconstruct(self.source, self.output, **options)

    def test_end_to_end_metric_vertical_face_and_immutable_source(self):
        self.planar_capture()
        before = self.snapshot()
        result = self.run_pipeline()
        self.assertEqual(self.snapshot(), before)
        self.assertEqual(result["status"], "complete")
        self.assertEqual(result["selected_frames"], 1)
        self.assertEqual(result["route_edges"], 1)
        self.assertGreater(result["surface_vertices"], 50)
        self.assertGreaterEqual(result["wall_candidates"], 1)
        self.assertTrue(all(abs(p[2] + 2) < 1e-5 for p in read_ply(self.output / "surface.ply")))
        plan = json.loads((self.output / "plan.json").read_text())
        self.assertEqual(plan["doors_xz_m"], [])
        self.assertTrue(all(abs(p[1] + 2) < 1e-5 for wall in plan["walls_xz_m"] for p in wall))
        manifest = json.loads((self.output / "reconstruction.json").read_text())
        self.assertEqual(manifest["result"]["pose_basis"], "recorded")
        self.assertEqual(
            manifest["result"]["settings"]["selected_ids_sha256_le_u64"],
            hashlib.sha256(struct.pack("<Q", 0)).hexdigest(),
        )
        self.assertEqual(verify_manifest(self.source, self.output)["artifacts"], 2)
        with self.assertRaises(FileExistsError):
            self.run_pipeline()
        with (self.output / "plan.json").open("a") as stream:
            stream.write("\n")
        with self.assertRaisesRegex(ValueError, "content"):
            verify_manifest(self.source, self.output)

    def test_failed_second_run_preserves_source_and_verified_sibling_then_retries(self):
        self.planar_capture()
        before = self.snapshot()
        self.run_pipeline()
        first = self.output
        saved = {file.name: file.read_bytes() for file in first.iterdir()}
        self.output = self.root / "retry"
        for point, failure in (
            ("TSDF.integrate", CancelledError()),
            ("TSDF.surface_points", MemoryError()),
            ("create_manifest", OSError(errno.ENOSPC, "no space")),
            ("verify_manifest", CancelledError()),
        ):
            with self.subTest(point=point):
                with (
                    patch("tools.reconstruction.recording." + point, side_effect=failure),
                    self.assertRaises(type(failure)) as caught,
                ):
                    self.run_pipeline()
                self.assertIs(caught.exception, failure)
                self.assertEqual(self.snapshot(), before)
                self.assertEqual(set(self.root.iterdir()), {first, self.source})
                self.assertEqual({file.name: file.read_bytes() for file in first.iterdir()}, saved)
                verify_manifest(self.source, first)
        self.run_pipeline()
        self.assertEqual({file.name: file.read_bytes() for file in self.output.iterdir()}, saved)
        self.assertEqual(self.snapshot(), before)

    def test_android_golden_package_matches_actual_pipeline(self):
        self.planar_capture()
        self.run_pipeline()
        golden = (
            Path(__file__).parents[2] / "app/src/test/resources/reconstruction-candidate-v1.zip"
        )
        expected = {
            f"{role}/{p.name}": p.read_bytes()
            for role, root in (("capture", self.source), ("result", self.output))
            for p in root.iterdir()
        }
        with zipfile.ZipFile(golden) as archive:
            self.assertEqual(set(archive.namelist()), set(expected))
            self.assertEqual(len(archive.namelist()), len(expected))
            for name, data in expected.items():
                if name == "result/reconstruction.json":
                    self.assertEqual(json.loads(archive.read(name)), json.loads(data))
                else:
                    self.assertEqual(archive.read(name), data)

    def test_recovered_or_empty_is_partial_and_no_other_stream_fallback(self):
        self.planar_capture()
        (self.source / "complete.json").unlink()
        result = self.run_pipeline(bounds=(0, 0, 1, 1, 1, 2))
        self.assertEqual(result["status"], "partial")
        self.assertEqual(result["surface_vertices"], 0)
        self.assertEqual(result["wall_candidates"], 0)
        manifest = json.loads((self.output / "reconstruction.json").read_text())
        self.assertIn("recovered_recording", manifest["result"]["settings"]["partial_reasons"])
        self.assertIn("no_supported_surface", manifest["result"]["settings"]["partial_reasons"])
        self.output = self.root / "missing"
        with self.assertRaisesRegex(ValueError, "lacks"):
            self.run_pipeline(kind="SMOOTHED")
        self.assertFalse(self.output.exists())

    def test_wall_candidate_without_route_evidence_is_partial(self):
        self.planar_capture()
        with (self.source / "poses.csv").open(newline="") as stream:
            poses = list(csv.DictReader(stream))
        with (FIXTURE / "poses.csv").open(newline="") as stream:
            poses[1] = list(csv.DictReader(stream))[1]
        write_rows(self.source / "poses.csv", POSE_FIELDS, poses)
        result = self.run_pipeline()
        self.assertEqual(result["status"], "partial")
        self.assertEqual(result["route_edges"], 0)
        self.assertGreater(result["wall_candidates"], 0)
        manifest = json.loads((self.output / "reconstruction.json").read_text())
        self.assertIn("no_route_evidence", manifest["result"]["settings"]["partial_reasons"])

    def test_raw_and_smoothed_results_are_independent(self):
        self.planar_capture()
        with (self.source / "depth.csv").open(newline="") as stream:
            raw = next(csv.DictReader(stream))
        w, h = int(raw["width"]), int(raw["height"])
        payload = self.source / "depth.bin"
        smooth = dict(raw, id=1, kind="SMOOTHED", offset=payload.stat().st_size, confidence_bytes=0)
        with payload.open("ab") as stream:
            stream.write(struct.pack(f"<{w * h}H", *([1800] * (w * h))))
        write_rows(self.source / "depth.csv", DEPTH_FIELDS, [raw, smooth])
        marker = self.source / "complete.json"
        data = json.loads(marker.read_text())
        data["depth_count"] = 2
        marker.write_text(json.dumps(data))
        self.run_pipeline()
        raw_output = self.output
        self.output = self.root / "smoothed"
        smoothed = self.run_pipeline(kind="SMOOTHED")
        self.assertEqual(smoothed["selected_frames"], 1)
        self.assertTrue(all(abs(p[2] + 2) < 1e-5 for p in read_ply(raw_output / "surface.ply")))
        self.assertTrue(all(abs(p[2] + 1.8) < 1e-5 for p in read_ply(self.output / "surface.ply")))
        manifest = json.loads((self.output / "reconstruction.json").read_text())
        self.assertEqual(manifest["source"]["declared_inputs"], ["poses", "smoothed_depth"])
        self.assertEqual(manifest["result"]["settings"]["first_selected_id"], 1)

    def test_available_unlinked_depth_fails_without_result(self):
        self.planar_capture()
        with (self.source / "depth.csv").open(newline="") as stream:
            row = next(csv.DictReader(stream))
        row["pose_id"] = ""
        write_rows(self.source / "depth.csv", DEPTH_FIELDS, [row])
        with self.assertRaisesRegex(ValueError, "No fresh calibrated"):
            self.run_pipeline()
        self.assertFalse(self.output.exists())

    def test_source_change_after_geometry_fails_closed(self):
        self.planar_capture()

        def changed(*args, **kwargs):
            result = proposals(*args, **kwargs)
            with (self.source / "manifest.json").open("a") as stream:
                stream.write("\n")
            return result

        with patch("tools.reconstruction.recording.proposals", side_effect=changed):
            with self.assertRaisesRegex(ValueError, "Source recording changed"):
                self.run_pipeline()
        self.assertFalse(self.output.exists())

    def test_tilted_axes_are_refused(self):
        self.planar_capture()
        with (self.source / "poses.csv").open(newline="") as stream:
            poses = list(csv.DictReader(stream))
        for degrees, refused in ((0.9, False), (1.1, True), (90, True)):
            for pose in poses:  # around z, as with the phone held upright
                half = math.radians(degrees) / 2
                pose.update(
                    anchor_qx=0, anchor_qy=0, anchor_qz=math.sin(half), anchor_qw=math.cos(half)
                )
            write_rows(self.source / "poses.csv", POSE_FIELDS, poses)
            if refused:
                with self.assertRaisesRegex(ValueError, "tilted"):
                    self.run_pipeline()
                self.assertFalse(self.output.exists())
            else:
                self.run_pipeline()
                shutil.rmtree(self.output)

    def test_a_tilted_pose_outside_every_route_is_refused(self):
        self.planar_capture()
        with (self.source / "poses.csv").open(newline="") as stream:
            poses = list(csv.DictReader(stream))
        poses[1].update(frame_ns=poses[0]["frame_ns"], anchor_qx=0, anchor_qy=0)
        poses[1].update(anchor_qz=math.sqrt(0.5), anchor_qw=math.sqrt(0.5))
        write_rows(self.source / "poses.csv", POSE_FIELDS, poses)
        with (self.source / "depth.csv").open(newline="") as stream:
            depth = next(csv.DictReader(stream))
        depth.update(pose_id=1, elapsed_ns=130)
        write_rows(self.source / "depth.csv", DEPTH_FIELDS, [depth])
        with self.assertRaisesRegex(ValueError, "tilted"):
            self.run_pipeline()
        self.assertFalse(self.output.exists())

    def test_route_never_connects_across_pause_segment_duplicate_gap_or_jump(self):
        with (self.source / "poses.csv").open(newline="") as stream:
            template = next(csv.DictReader(stream))
        records = []
        values = [
            (0, "TRACKING", 0, 10),
            (0, "TRACKING", 0.1, 20),
            (0, "PAUSED", 0, 30),
            (0, "TRACKING", 0.2, 40),
            (0, "TRACKING", 0.3, 50),
            (1, "TRACKING", 0.4, 60),
            (0, "TRACKING", 0.5, 70),
            (0, "TRACKING", 0.6, 70),
            (0, "TRACKING", 0.7, 80),
            (0, "TRACKING", 0.8, 400_000_000),
            (0, "TRACKING", 2, 400_000_010),
            (0, "TRACKING", 2.1, 400_000_020),
        ]
        for i, (segment, state, x, t) in enumerate(values):
            r = dict(
                template,
                id=i,
                segment=segment,
                tracking=state,
                x=1 + x,
                frame_ns=t,
                elapsed_ns=t + 100,
            )
            if state == "PAUSED":
                for field in POSE_FIELDS[5:19]:
                    r[field] = ""
            records.append(r)
        write_rows(self.source / "poses.csv", POSE_FIELDS, records)
        edges = observed_route_edges(self.source, 0, dict(complete=True, pose_count=len(records)))
        rounded = [tuple(round(p[0], 3) for p in edge) for edge in edges]
        self.assertEqual(rounded, [(0, 0.1), (0.2, 0.3), (2, 2.1)])

    def test_explicit_route_edges_do_not_bridge_gap(self):
        points = [(x / 10, y / 10, 0) for x in range(-10, 11) for y in range(3, 19)]
        # Two disconnected route pieces do not cross the wall as a single path.
        edges = [((0, -2), (0, -1)), ((0, 1), (0, 2))]
        self.assertTrue(proposals(points, floor_y=0, route_segments=edges)["walls_xz_m"])
        self.assertFalse(proposals(points, floor_y=0, route=[(0, -2), (0, 2)])["walls_xz_m"])


if __name__ == "__main__":
    unittest.main()
