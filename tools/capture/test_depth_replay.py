import csv
import hashlib
import json
import math
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.capture.depth_replay import (
    depth_replay,
    pinhole_transforms,
    source_signature,
    write_index,
)
from tools.capture.reader import DEPTH_FIELDS, POSE_FIELDS, frame_points, pose_point


def apply(matrix, point):
    return tuple(sum(row[i] * point[i] for i in range(3)) + row[3] for row in matrix[:3])


class ReplayTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.run = self.root / "capture"
        shutil.copytree(Path(__file__).parents[1] / "fixtures" / "capture-v1", self.run)

    def append_frame(
        self,
        segment=0,
        kind="RAW",
        *,
        anchor=True,
        linked=True,
        stamp=None,
        camera=(2, 2, 3, 0, 0, 0, 1),
    ):
        with (self.run / "poses.csv").open(newline="") as stream:
            poses = list(csv.DictReader(stream))
        with (self.run / "depth.csv").open(newline="") as stream:
            frames = list(csv.DictReader(stream))
        pose_id, frame_id = len(poses), len(frames)
        pose = poses[0].copy()
        frame = frames[0].copy()
        pose.update(id=pose_id, elapsed_ns=140 + pose_id, frame_ns=60 + frame_id, segment=segment)
        for key, value in zip(("x", "y", "z", "qx", "qy", "qz", "qw"), camera):
            pose[key] = value
        if not anchor:
            for field in ("x", "y", "z", "qx", "qy", "qz", "qw"):
                pose["anchor_" + field] = ""
        with (self.run / "poses.csv").open("a", newline="") as stream:
            csv.DictWriter(stream, fieldnames=POSE_FIELDS, lineterminator="\n").writerow(pose)
        binary = self.run / "depth.bin"
        frame.update(
            id=frame_id,
            elapsed_ns=pose["elapsed_ns"],
            frame_ns=pose["frame_ns"],
            depth_ns=pose["frame_ns"] if stamp is None else stamp,
            pose_id=pose_id if linked else "",
            segment=segment,
            offset=binary.stat().st_size,
            kind=kind,
            confidence_bytes=2 if kind == "RAW" else 0,
        )
        with binary.open("ab") as stream:
            stream.write(b"\xe8\x03\x00\x00" + (b"\xff\x00" if kind == "RAW" else b""))
        with (self.run / "depth.csv").open("a", newline="") as stream:
            csv.DictWriter(stream, fieldnames=DEPTH_FIELDS, lineterminator="\n").writerow(frame)
        complete = self.run / "complete.json"
        final = json.loads(complete.read_text())
        final.update(pose_count=pose_id + 1, depth_count=frame_id + 1, end_elapsed_ns=1000)
        complete.write_text(json.dumps(final))

    def test_cv_camera_conversion_matches_actual_ar_reprojection(self):
        # Rotation in both transforms, not merely a translated identity anchor.
        half = math.sqrt(0.5)
        camera = (2.0, -1.0, 3.0, 0.0, half, 0.0, half)
        anchor = (-1.0, 4.0, 0.5, half, 0.0, 0.0, half)
        c2a, a2c = pinhole_transforms(camera, anchor)
        for point in [(0, 0, 0), (-0.5, 0.25, 1), (2, -3, 4)]:
            ar_point = (point[0], -point[1], -point[2])
            expected = pose_point(anchor, pose_point(camera, ar_point), inverse=True)
            actual = apply(c2a, point)
            for x, y in zip(expected, actual):
                self.assertAlmostEqual(x, y, places=7)
            for x, y in zip(point, apply(a2c, actual)):
                self.assertAlmostEqual(x, y, places=7)
        self.assertEqual(c2a[3], [0, 0, 0, 1])
        self.assertEqual(a2c[3], [0, 0, 0, 1])

    def test_source_pose_and_timestamp_isolation(self):
        self.append_frame(stamp=49)  # old RAW timestamp, not independent evidence
        self.append_frame(anchor=False)
        self.append_frame(linked=False)
        self.append_frame(segment=1)
        self.append_frame(kind="SMOOTHED", stamp=49)  # separate source
        self.append_frame(stamp=80)
        with depth_replay(self.run, 0) as (frames, report):
            selected = list(frames)
        self.assertEqual([f["id"] for f in selected], [0, 5, 6])
        self.assertEqual(
            report["by_kind"]["RAW"],
            dict(
                available=5,
                selected=2,
                excluded_no_pose=1,
                excluded_missing_pose=0,
                excluded_no_anchor=1,
                excluded_nonfresh=1,
            ),
        )
        self.assertEqual(report["by_kind"]["SMOOTHED"]["selected"], 1)
        self.assertIsNone(selected[1]["confidence_offset"])
        self.assertEqual(selected[1]["confidence_bytes"], 0)
        self.assertEqual(selected[2]["camera_to_anchor"][0][3], 1)
        self.assertEqual(selected[0]["confidence_offset"], 4)
        self.assertEqual(selected[0]["depth_bytes"], 4)
        with depth_replay(self.run, 1, ("RAW",)) as (frames, _):
            self.assertEqual([f["id"] for f in frames], [4])

    def test_first_seen_without_pose_cannot_be_repaired_by_repeated_image(self):
        self.append_frame(linked=False, stamp=60)
        self.append_frame(stamp=60, camera=(9, 2, 3, 0, 0, 0, 1))
        self.append_frame(anchor=False, stamp=62)
        self.append_frame(stamp=62)
        self.append_frame(stamp=64)
        self.append_frame(kind="SMOOTHED", stamp=60)
        with depth_replay(self.run, 0) as (frames, report):
            selected = list(frames)
        self.assertEqual([frame["id"] for frame in selected], [0, 5, 6])
        self.assertEqual(
            report["by_kind"]["RAW"],
            dict(
                available=6,
                selected=2,
                excluded_no_pose=1,
                excluded_missing_pose=0,
                excluded_no_anchor=1,
                excluded_nonfresh=2,
            ),
        )
        self.assertEqual(report["by_kind"]["SMOOTHED"]["selected"], 1)

    def test_payload_and_pinhole_coordinates_reproduce_calibrated_point(self):
        with depth_replay(self.run, 0, ("RAW",)) as (frames, _):
            frame = next(frames)
        with (self.run / "depth.csv").open(newline="") as stream:
            row = next(csv.DictReader(stream))
        with (self.run / "depth.bin").open("rb") as stream:
            ((x, y, z, confidence),) = frame_points(stream, row)
        self.assertEqual(confidence, 255)
        self.assertEqual(apply(frame["camera_to_anchor"], (x, -y, -z)), (-0.5, 0.25, -1.0))
        self.assertEqual(frame["intrinsics"], dict(fx=2.0, fy=2.0, cx=1.0, cy=0.5))
        self.assertEqual(frame["depth_ns"], 49)
        self.assertEqual(frame["frame_ns"], 50)
        self.assertEqual(frame["pose_id"], 0)

    def test_index_preserves_source_hashes_and_no_overwrite(self):
        out = self.root / "index.jsonl"
        report = write_index(self.run, out, 0)
        data = [json.loads(line) for line in out.read_text().splitlines()]
        self.assertEqual([d["type"] for d in data], ["header", "frame", "summary"])
        payload = (self.run / "depth.bin").read_bytes()
        self.assertEqual(
            data[0]["source_files"]["depth.bin"],
            {"bytes": len(payload), "sha256": hashlib.sha256(payload).hexdigest()},
        )
        self.assertEqual(data[-1]["by_kind"], report["by_kind"])
        original = out.read_bytes()
        with self.assertRaises(FileExistsError):
            write_index(self.run, out, 0)
        self.assertEqual(out.read_bytes(), original)
        with self.assertRaisesRegex(ValueError, "outside recording"):
            write_index(self.run, self.run / "bad.jsonl", 0)

    def test_recovered_prefix_and_no_eligible_frames_cleanup(self):
        (self.run / "complete.json").unlink()
        with (self.run / "depth.bin").open("ab") as stream:
            stream.write(b"unindexed")
        out = self.root / "recovered.jsonl"
        report = write_index(self.run, out, 0)
        self.assertFalse(report["capture_complete"])
        self.assertEqual(report["by_kind"]["RAW"]["selected"], 1)
        failed = self.root / "missing.jsonl"
        with self.assertRaisesRegex(ValueError, "No eligible"):
            write_index(self.run, failed, 99)
        self.assertFalse(failed.exists())

    def test_unresolved_pose_in_interrupted_capture_is_counted(self):
        self.append_frame(stamp=80)
        (self.run / "complete.json").unlink()
        path = self.run / "depth.csv"
        with path.open(newline="") as stream:
            frames = list(csv.DictReader(stream))
        frames[0]["pose_id"] = "99"
        with path.open("w", newline="") as stream:
            writer = csv.DictWriter(stream, fieldnames=DEPTH_FIELDS, lineterminator="\n")
            writer.writeheader()
            writer.writerows(frames)
        with depth_replay(self.run, 0, ("RAW",)) as (frames, report):
            self.assertEqual([frame["id"] for frame in frames], [1])
        self.assertEqual(report["by_kind"]["RAW"]["excluded_missing_pose"], 1)
        self.assertFalse(report["capture_complete"])

    def test_invalid_quaternion_is_refused(self):
        with self.assertRaisesRegex(ValueError, "Invalid quaternion"):
            pinhole_transforms((0, 0, 0, 0, 0, 0, 0), (0, 0, 0, 0, 0, 0, 1))

    def test_changed_source_refuses_partial_index(self):
        signature = source_signature(self.run)
        changed = list(signature)
        changed[-1] = None
        failed = self.root / "changing.jsonl"
        # Change only at the final validation, after rows have been emitted.
        with patch(
            "tools.capture.depth_replay.source_signature",
            side_effect=[signature, signature, signature, signature, changed],
        ):
            with self.assertRaisesRegex(ValueError, "Recording changed"):
                write_index(self.run, failed, 0)
        self.assertFalse(failed.exists())


if __name__ == "__main__":
    unittest.main()
