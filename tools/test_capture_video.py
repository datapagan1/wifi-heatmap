import csv
import json
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest.mock import patch

from capture_reader import VIDEO_CLIP_FIELDS, VIDEO_FIELDS
from capture_video import COPY_CHUNK, extract_clip, source_signature


class CaptureVideoTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.recording = self.root / "recording"
        shutil.copytree(Path(__file__).parent / "fixtures" / "capture-v1", self.recording)

    def append_clip(self):
        config = b"\x00\x00\x00\x01\x40test"
        # Deliberately larger than one copy buffer and structurally Annex B, not decodable.
        units = [b"\x00\x00\x01\x26" + b"x" * (COPY_CHUNK + 1), b"\x00\x00\x01\x02other"]
        configs = self.recording / "video_config.bin"
        payload = self.recording / "video.bin"
        with (self.recording / "video_clips.csv").open("a", newline="") as out:
            csv.DictWriter(out, VIDEO_CLIP_FIELDS, lineterminator="\n").writerow(
                dict(id=1, elapsed_ns=145, segment=1, codec="H265", width=1280, height=720,
                     rotation_degrees=270, offset=configs.stat().st_size, bytes=len(config)))
        with configs.open("ab") as out:
            out.write(config)
        for i, unit in enumerate(units):
            with (self.recording / "video.csv").open("a", newline="") as out:
                csv.DictWriter(out, VIDEO_FIELDS, lineterminator="\n").writerow(
                    dict(id=i + 1, clip_id=1, elapsed_ns=145 + i, frame_ns=60 + i, segment=1,
                         pts_us=60 - 10 * i, key_frame="true" if not i else "false",
                         offset=payload.stat().st_size, bytes=len(unit)))
            with payload.open("ab") as out:
                out.write(unit)
        marker = self.recording / "complete.json"
        final = json.loads(marker.read_text())
        final.update(video_clip_count=2, video_count=3)
        marker.write_text(json.dumps(final))
        return config, units

    def test_selected_clip_preserves_decode_order_and_metadata(self):
        config, units = self.append_clip()
        destination = self.root / "export"
        source = source_signature(self.recording)
        info = extract_clip(self.recording, 1, destination)
        self.assertEqual(info["access_units"], 2)
        self.assertEqual(info["unresolved_pose_links"], 0)
        self.assertEqual((destination / "clip.h265").read_bytes(), config + b"".join(units))
        with (destination / "access_units.csv").open() as stream:
            sidecar = list(csv.DictReader(stream))
        self.assertEqual([int(row["pts_us"]) for row in sidecar], [60, 50])
        self.assertEqual([int(row["output_offset"]) for row in sidecar], [len(config), len(config) + len(units[0])])
        self.assertEqual({row["pose_link_state"] for row in sidecar}, {"ABSENT"})
        meta = json.loads((destination / "clip.json").read_text())
        self.assertEqual(meta["original_clip_fields"]["rotation_degrees"], "270")
        self.assertEqual(meta["config_bytes"], len(config))
        self.assertEqual(source_signature(self.recording), source)

    def test_interrupted_prefix_with_unresolved_pose(self):
        config, units = self.append_clip()
        path = self.recording / "video.bin"
        path.write_bytes(path.read_bytes()[:-2])
        (self.recording / "complete.json").unlink()
        poses = self.recording / "poses.csv"
        poses.write_bytes(poses.read_bytes().splitlines(keepends=True)[0])
        destination = self.root / "prefix"
        info = extract_clip(self.recording, 1, destination)
        self.assertFalse(info["capture_complete"])
        self.assertTrue(info["run_video_cut_short"])
        self.assertEqual(info["access_units"], 1)
        self.assertEqual((destination / "clip.h265").read_bytes(), config + units[0])
        first = self.root / "first"
        info = extract_clip(self.recording, 0, first)
        self.assertEqual(info["unresolved_pose_links"], 1)
        self.assertIn("UNRESOLVED", (first / "access_units.csv").read_text())

    def test_before_video_missing_config_and_strict_complete(self):
        path = self.recording / "video_config.bin"
        path.unlink()
        with self.assertRaises(FileNotFoundError):
            extract_clip(self.recording, 0, self.root / "strict")
        (self.recording / "complete.json").unlink()
        with self.assertRaisesRegex(ValueError, "clip not present"):
            extract_clip(self.recording, 0, self.root / "interrupted")
        manifest = self.recording / "manifest.json"
        data = json.loads(manifest.read_text())
        del data["streams"]["video"]
        manifest.write_text(json.dumps(data))
        with self.assertRaisesRegex(ValueError, "clip not present"):
            extract_clip(self.recording, 0, self.root / "older")

    def test_no_overwrite_no_source_write_and_storage_preflight(self):
        destination = self.root / "export"
        source = source_signature(self.recording)
        with patch("capture_video.shutil.disk_usage") as space:
            space.return_value.free = 1
            with self.assertRaisesRegex(ValueError, "Not enough storage"):
                extract_clip(self.recording, 0, destination)
        self.assertFalse(destination.exists())
        with self.assertRaisesRegex(ValueError, "outside recording"):
            extract_clip(self.recording, 0, self.recording / "inside")
        info = extract_clip(self.recording, 0, destination)
        self.assertEqual(info["access_units"], 1)
        original = (destination / "clip.h264").read_bytes()
        with self.assertRaises(FileExistsError):
            extract_clip(self.recording, 0, destination)
        self.assertEqual((destination / "clip.h264").read_bytes(), original)
        self.assertEqual(source_signature(self.recording), source)

    def test_cleanup_if_source_changes_or_clip_has_no_frames(self):
        destination = self.root / "export"
        before = source_signature(self.recording)
        changed = list(before)
        changed[-1] = None
        with patch("capture_video.source_signature", side_effect=[before, before, changed]):
            with self.assertRaisesRegex(ValueError, "Recording changed"):
                extract_clip(self.recording, 0, destination)
        self.assertFalse(destination.exists())
        (self.recording / "complete.json").unlink()
        (self.recording / "video.bin").write_bytes(b"")
        with self.assertRaisesRegex(ValueError, "No complete access units"):
            extract_clip(self.recording, 0, destination)
        self.assertFalse(destination.exists())
