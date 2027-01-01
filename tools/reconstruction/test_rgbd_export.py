import hashlib
import io
import json
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.reconstruction.rgbd_export import (
    FR3_SEQUENCES,
    PREFIX,
    checked_lock,
    export_locked,
    extract_camera_members,
    frame_fields,
    index_rows,
    native_report,
)

PNG = b"\x89PNG\r\n\x1a\nsynthetic-byte-fixture"


class ReaderTest(unittest.TestCase):
    def test_strict_timestamp_and_path(self):
        self.assertEqual(
            index_rows(b"1.000001 rgb/1.000001.png\n", "rgb"), {1000001000: "rgb/1.000001.png"}
        )
        for payload in (
            b"1.0 ../groundtruth.txt",
            b"1.0 rgb/2.0.png",
            b"1.0 rgb/1.0.png\n1.00 rgb/1.00.png",
            b"2.0 rgb/2.0.png\n1.0 rgb/1.0.png",
            b"1.0000000001 rgb/1.0000000001.png",
        ):
            with self.assertRaises(ValueError):
                index_rows(payload, "rgb")

    def test_stream_members_hashes_reference_never_extracted(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            indexes = {
                kind: f"1.000001 {kind}/1.000001.png\n".encode() for kind in ("rgb", "depth")
            }
            hashes = {kind: hashlib.sha256(data).hexdigest() for kind, data in indexes.items()}
            archive = path / "camera.tgz"
            with tarfile.open(archive, "w:gz") as t:
                members = {f"{kind}.txt": data for kind, data in indexes.items()}
                members.update({f"{kind}/1.000001.png": PNG for kind in indexes})
                members["groundtruth.txt"] = b"not parsed"
                for name, payload in members.items():
                    info = tarfile.TarInfo(PREFIX + name)
                    info.size = len(payload)
                    t.addfile(info, io.BytesIO(payload))
            root = path / "frames"
            root.mkdir()
            records, digests = extract_camera_members(archive, root, hashes)
            self.assertEqual(
                sorted(p.relative_to(root).as_posix() for p in root.rglob("*") if p.is_file()),
                ["depth/1.000001.png", "rgb/1.000001.png"],
            )
            row = frame_fields({"rgb_ns": 1000001000, "depth_ns": None}, records, digests)
            self.assertEqual(row["rgb_sha256"], hashlib.sha256(PNG).hexdigest())
            self.assertIsNone(row["depth_file"])
            bad = path / "bad"
            bad.mkdir()
            with self.assertRaises(ValueError):
                extract_camera_members(archive, bad, hashes | {"rgb": "0" * 64})


class NativeReportTest(unittest.TestCase):
    def test_relative_provenance_after_failed_factor(self):
        try:
            import numpy as np
        except ImportError:
            self.skipTest("NumPy unavailable")
        times = [100_000_000, 130_000_000, 160_000_000, 190_000_000]

        def estimate(a, b):
            if b["rgb_ns"] == 160_000_000:
                return None, {"reason": "synthetic_refusal"}
            return np.eye(4), {"reason": None}

        rows = native_report(times, times, estimate)
        self.assertEqual([r["factor"] for r in rows], ["anchor", "accepted", "failed", "accepted"])
        self.assertEqual(rows[1]["previous_paired_rgb_ns"], times[0])
        self.assertEqual(rows[1]["dt_ns"], 30_000_000)
        self.assertIsNotNone(rows[1]["source_to_destination"])
        self.assertEqual(rows[2]["estimator"]["reason"], "synthetic_refusal")
        self.assertIsNone(rows[2]["source_to_destination"])
        self.assertIsNotNone(rows[3]["source_to_destination"])
        self.assertIsNone(rows[3]["camera_to_anchor"])


class Fr3LockTest(unittest.TestCase):
    def test_explicit_fr3_camera_lock(self):
        from tools.reconstruction import rgbd_chain

        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            sequence = FR3_SEQUENCES[1]
            indexes = {kind: f"1.0 {kind}/1.0.png\n".encode() for kind in ("rgb", "depth")}
            archive = path / "camera.tgz"
            with tarfile.open(archive, "w:gz") as t:
                members = {f"{kind}.txt": data for kind, data in indexes.items()}
                members.update({f"{kind}/1.0.png": PNG for kind in indexes})
                members["groundtruth.txt"] = b"must never be extracted"
                for name, payload in members.items():
                    info = tarfile.TarInfo(f"rgbd_dataset_{sequence}/{name}")
                    info.size = len(payload)
                    t.addfile(info, io.BytesIO(payload))
            lock = {
                "sequence": sequence,
                "archive_sha256": hashlib.sha256(archive.read_bytes()).hexdigest(),
                "archive_bytes": archive.stat().st_size,
                "index_sha256": {k: hashlib.sha256(v).hexdigest() for k, v in indexes.items()},
                "index_counts": {"rgb": 1, "depth": 1},
                "keyframe_count": 1,
            }
            lock_path = path / "lock.json"
            lock_path.write_text(json.dumps(lock))
            sha = hashlib.sha256(lock_path.read_bytes()).hexdigest()
            self.assertEqual(checked_lock(lock_path, sha), lock)
            with self.assertRaises(ValueError):
                checked_lock(lock_path, "0" * 64)
            for changes in (
                {"sequence": "freiburg1_room"},
                {"reference_sha256": "0" * 64},
                {"archive_bytes": True},
                {"index_counts": {"rgb": 1}},
            ):
                lock_path.write_text(json.dumps(lock | changes))
                with self.assertRaises(ValueError):
                    checked_lock(lock_path, hashlib.sha256(lock_path.read_bytes()).hexdigest())

            try:
                import cv2  # noqa: F401
                import numpy  # noqa: F401
            except ImportError:
                self.skipTest("OpenCV and NumPy required")
            out = path / "export"
            # One paired camera row needs no image decode/motion estimate.
            with patch("tools.reconstruction.rgbd_export.tools_revision", return_value="a" * 64):
                with self.assertRaises(ValueError):
                    export_locked(archive, out, lock)
                manifest = export_locked(archive, out, lock, sha)
            self.assertEqual(manifest["sequence"], sequence)
            self.assertEqual(manifest["source_lock_sha256"], sha)
            self.assertEqual(manifest["calibration"], rgbd_chain.calibration(sequence)[0])
            self.assertEqual(len(manifest["keyframes"]), 1)
            self.assertEqual(len(list(out.rglob("*.png"))), 2)
            self.assertFalse(any(out.rglob("groundtruth.txt")))
            self.assertEqual(manifest["index_sha256"], lock["index_sha256"])
