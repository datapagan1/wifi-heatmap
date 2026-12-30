import csv
from contextlib import redirect_stdout
import io
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from tools.capture.reader import VIDEO_CLIP_FIELDS, VIDEO_FIELDS
from tools.capture.video import COPY_CHUNK, decode_check, extract_clip, main, source_signature


class CaptureVideoTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.recording = self.root / "recording"
        shutil.copytree(Path(__file__).parents[1] / "fixtures" / "capture-v1", self.recording)

    def append_clip(self):
        config = b"\x00\x00\x00\x01\x40test"
        # Deliberately larger than one copy buffer and structurally Annex B, not decodable.
        units = [b"\x00\x00\x01\x26" + b"x" * (COPY_CHUNK + 1), b"\x00\x00\x01\x02other"]
        configs = self.recording / "video_config.bin"
        payload = self.recording / "video.bin"
        with (self.recording / "video_clips.csv").open("a", newline="") as out:
            csv.DictWriter(out, VIDEO_CLIP_FIELDS, lineterminator="\n").writerow(
                dict(
                    id=1,
                    elapsed_ns=145,
                    segment=1,
                    codec="H265",
                    width=1280,
                    height=720,
                    rotation_degrees=270,
                    offset=configs.stat().st_size,
                    bytes=len(config),
                )
            )
        with configs.open("ab") as out:
            out.write(config)
        for i, unit in enumerate(units):
            with (self.recording / "video.csv").open("a", newline="") as out:
                csv.DictWriter(out, VIDEO_FIELDS, lineterminator="\n").writerow(
                    dict(
                        id=i + 1,
                        clip_id=1,
                        elapsed_ns=145 + i,
                        frame_ns=60 + i,
                        segment=1,
                        pts_us=60 - 10 * i,
                        key_frame="true" if not i else "false",
                        offset=payload.stat().st_size,
                        bytes=len(unit),
                    )
                )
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
        self.assertEqual(
            [int(row["output_offset"]) for row in sidecar],
            [len(config), len(config) + len(units[0])],
        )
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
        with patch("tools.capture.video.shutil.disk_usage") as space:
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

    def test_optional_decode_check_has_no_default_dependency_or_raw_logs(self):
        dest = self.root / "video"
        info = extract_clip(self.recording, 0, dest)
        before = {p.name: p.read_bytes() for p in dest.iterdir()}
        with patch("tools.capture.video.shutil.which", return_value=None):
            self.assertEqual(
                decode_check(dest, info),
                {"status": "UNAVAILABLE", "expected_access_units": 1, "decoded_frames": None},
            )
        with (
            patch("tools.capture.video.shutil.which", return_value="/usr/bin/ffmpeg"),
            patch("tools.capture.video.subprocess.Popen") as popen,
        ):
            process = popen.return_value.__enter__.return_value
            process.stdout = iter(
                ["frame=0\n", "progress=continue\n", "frame=1\n", "progress=end\n"]
            )
            process.wait.return_value = 0
            self.assertEqual(
                decode_check(dest, info),
                {"status": "PASSED", "expected_access_units": 1, "decoded_frames": 1},
            )
            command = popen.call_args.args[0]
            self.assertIn("-xerror", command)
            self.assertEqual(command[command.index("-f") + 1], "h264")
            self.assertEqual(command[command.index("-fps_mode") + 1], "passthrough")
            self.assertEqual(command[-3:], ["-f", "null", "-"])
            self.assertEqual(popen.call_args.kwargs["stderr"], subprocess.DEVNULL)
            process.stdout = iter(["frame=0\n", "progress=end\n"])
            self.assertEqual(decode_check(dest, info)["status"], "COUNT_MISMATCH")
            process.stdout = iter(["frame=1\n", "progress=continue\n"])
            self.assertEqual(decode_check(dest, info)["status"], "FAILED")
            process.stdout = iter(["frame=1\n", "progress=end\n"])
            process.wait.return_value = 1
            self.assertEqual(decode_check(dest, info)["status"], "FAILED")
        self.assertEqual({p.name: p.read_bytes() for p in dest.iterdir()}, before)

    def test_cli_optional_check_retains_extracted_data_on_failure(self):
        dest = self.root / "without"
        args = ["capture_video.py", str(self.recording), str(dest), "--clip", "0"]
        with (
            patch("sys.argv", args),
            patch("tools.capture.video.decode_check") as check,
            redirect_stdout(io.StringIO()) as output,
        ):
            self.assertEqual(main(), 0)
            self.assertNotIn("decode_check", json.loads(output.getvalue()))
            check.assert_not_called()
        failed = self.root / "failed"
        args[2] = str(failed)
        args.append("--decode-check")
        with (
            patch("sys.argv", args),
            patch("tools.capture.video.shutil.which", return_value=None),
            redirect_stdout(io.StringIO()) as output,
        ):
            self.assertEqual(main(), 1)
            self.assertEqual(json.loads(output.getvalue())["decode_check"]["status"], "UNAVAILABLE")
        self.assertTrue((failed / "clip.h264").is_file())
        self.assertTrue((failed / "access_units.csv").is_file())

    def test_cleanup_if_source_changes_or_clip_has_no_frames(self):
        destination = self.root / "export"
        before = source_signature(self.recording)
        changed = list(before)
        changed[-1] = None
        with patch("tools.capture.video.source_signature", side_effect=[before, before, changed]):
            with self.assertRaisesRegex(ValueError, "Recording changed"):
                extract_clip(self.recording, 0, destination)
        self.assertFalse(destination.exists())
        (self.recording / "complete.json").unlink()
        (self.recording / "video.bin").write_bytes(b"")
        with self.assertRaisesRegex(ValueError, "No complete access units"):
            extract_clip(self.recording, 0, destination)
        self.assertFalse(destination.exists())
