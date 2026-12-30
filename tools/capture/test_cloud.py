import csv
import json
import shutil
import struct
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.capture.cloud import write_segment_cloud
from tools.capture.reader import DEPTH_FIELDS, POSE_FIELDS


class SegmentCloudTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.recording = self.root / "run"
        shutil.copytree(Path(__file__).parents[1] / "fixtures" / "capture-v1", self.recording)

    def append_frame(self, segment, anchor=True, kind="RAW", linked=True):
        d = self.recording
        poses = d / "poses.csv"
        depth = d / "depth.csv"
        with poses.open(newline="") as stream:
            pose = next(csv.DictReader(stream))
        with depth.open(newline="") as stream:
            frame = next(csv.DictReader(stream))
        with poses.open("r", newline="") as stream:
            pose_id = len(list(csv.DictReader(stream)))
        with depth.open("r", newline="") as stream:
            frame_id = len(list(csv.DictReader(stream)))
        pose.update(
            id=pose_id, elapsed_ns=140 + pose_id, frame_ns=60 + frame_id, segment=segment, x=2
        )
        if not anchor:
            for field in ("x", "y", "z", "qx", "qy", "qz", "qw"):
                pose["anchor_" + field] = ""
        with poses.open("a", newline="") as stream:
            csv.DictWriter(stream, fieldnames=POSE_FIELDS, lineterminator="\n").writerow(pose)
        binary = d / "depth.bin"
        frame.update(
            id=frame_id,
            elapsed_ns=pose["elapsed_ns"],
            frame_ns=pose["frame_ns"],
            depth_ns=pose["frame_ns"],
            pose_id=pose_id if linked else "",
            segment=segment,
            offset=binary.stat().st_size,
            kind=kind,
            confidence_bytes=2 if kind == "RAW" else 0,
        )
        with binary.open("ab") as stream:
            stream.write(b"\xe8\x03\x00\x00" + (b"\xff\x00" if kind == "RAW" else b""))
        with depth.open("a", newline="") as stream:
            csv.DictWriter(stream, fieldnames=DEPTH_FIELDS, lineterminator="\n").writerow(frame)
        complete = d / "complete.json"
        final = json.loads(complete.read_text())
        final.update(pose_count=pose_id + 1, depth_count=frame_id + 1, end_elapsed_ns=1000)
        complete.write_text(json.dumps(final))

    def test_only_selected_kind_and_stable_segment(self):
        self.append_frame(0)
        self.append_frame(0, anchor=False)
        self.append_frame(1)
        self.append_frame(0, kind="SMOOTHED")
        self.append_frame(0, linked=False)
        out = self.root / "merged.ply"
        result = write_segment_cloud(self.recording, 0, "RAW", out)
        self.assertEqual(
            (
                result["selected_frames"],
                result["excluded_no_anchor"],
                result["excluded_no_pose"],
                result["vertices"],
            ),
            (2, 1, 1, 2),
        )
        header, data = out.read_bytes().split(b"end_header\n", 1)
        self.assertIn(b"element vertex 2", header)
        # Camera at x=1 then x=2, anchor at x=1. The valid point is -0.5 in camera.
        self.assertEqual(
            list(struct.iter_unpack("<fffB", data)),
            [(-0.5, 0.25, -1.0, 255), (0.5, 0.25, -1.0, 255)],
        )

    def test_no_overwrite_and_storage_preflight(self):
        self.append_frame(0)
        out = self.root / "out.ply"
        with patch("tools.capture.cloud.shutil.disk_usage") as space:
            space.return_value.free = 1
            with self.assertRaisesRegex(ValueError, "Not enough storage"):
                write_segment_cloud(self.recording, 0, "RAW", out)
        self.assertFalse(out.exists())
        write_segment_cloud(self.recording, 0, "RAW", out, stride=2)
        original = out.read_bytes()
        with self.assertRaises(FileExistsError):
            write_segment_cloud(self.recording, 0, "RAW", out)
        self.assertEqual(out.read_bytes(), original)
        with self.assertRaisesRegex(ValueError, "No frames"):
            write_segment_cloud(self.recording, 99, "RAW", self.root / "missing.ply")

    def test_explicit_stride_and_output_path(self):
        p = self.recording / "depth.bin"
        p.write_bytes(b"\xe8\x03\xe8\x03\xff\xff")
        out = self.root / "stride.ply"
        info = write_segment_cloud(self.recording, 0, "RAW", out, stride=2)
        self.assertEqual(info["vertices"], 1)
        self.assertEqual(info["point_stride"], 2)
        with self.assertRaisesRegex(ValueError, "outside recording"):
            write_segment_cloud(self.recording, 0, "RAW", self.recording / "bad.ply")
        self.assertFalse((self.recording / "bad.ply").exists())

    def test_smoothed_has_no_confidence(self):
        self.append_frame(0, kind="SMOOTHED")
        out = self.root / "smooth.ply"
        result = write_segment_cloud(self.recording, 0, "SMOOTHED", out)
        self.assertEqual(result["vertices"], 1)
        header, data = out.read_bytes().split(b"end_header\n", 1)
        self.assertNotIn(b"confidence", header)
        # Both depth pixels in fixture: second has zero depth, excluded without fake confidence.
        self.assertEqual(list(struct.iter_unpack("<fff", data)), [(0.5, 0.25, -1.0)])

    def test_interrupted_prefix_and_cleanup_on_change(self):
        (self.recording / "complete.json").unlink()
        with (self.recording / "depth.bin").open("ab") as stream:
            stream.write(b"unindexed")
        out = self.root / "interrupted.ply"
        result = write_segment_cloud(self.recording, 0, "RAW", out)
        self.assertFalse(result["capture_complete"])
        self.assertEqual(result["vertices"], 1)
        from tools.capture.cloud import source_signature

        signature = source_signature(self.recording)
        changed = list(signature)
        changed[-1] = None
        failed = self.root / "changed.ply"
        with patch(
            "tools.capture.cloud.source_signature", side_effect=[signature, signature, changed]
        ):
            with self.assertRaisesRegex(ValueError, "Recording changed"):
                write_segment_cloud(self.recording, 0, "RAW", failed)
        self.assertFalse(failed.exists())
