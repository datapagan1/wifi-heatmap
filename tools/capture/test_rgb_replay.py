import csv
from fractions import Fraction
import importlib.util
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

from tools.capture.reader import POSE_FIELDS, VIDEO_FIELDS, VIDEO_CLIP_FIELDS
from tools.capture.rgb_replay import PTSLinks, decode_rgb, write_ppm
from tools.capture.video import source_signature


class PTSLinkTest(unittest.TestCase):
    def test_out_of_order_submission_preserves_exact_pts(self):
        links = PTSLinks()
        for pts in (100, 400, 200, 300):
            links.submit(dict(pts_us=str(pts)))
        for pts in (100, 200, 300, 400):
            self.assertEqual(links.resolve(pts, None)["pts_us"], str(pts))
        links.finish()

    def test_missing_duplicate_unmatched_and_nonmonotonic(self):
        links = PTSLinks()
        links.submit(dict(pts_us="1"))
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            links.submit(dict(pts_us="1"))
        with self.assertRaisesRegex(ValueError, "no PTS"):
            links.resolve(None, None)
        with self.assertRaisesRegex(ValueError, "unique"):
            links.resolve(2, None)
        with self.assertRaisesRegex(ValueError, "did not emit"):
            links.finish()
        links.submit(dict(pts_us="3"))
        links.resolve(3, None)
        with self.assertRaisesRegex(ValueError, "not increasing"):
            links.resolve(1, None)

    def test_exact_time_base_conversion(self):
        links = PTSLinks()
        links.submit(dict(pts_us="2000"))
        self.assertEqual(links.resolve(2, Fraction(1, 1000))["pts_us"], "2000")
        links.finish()
        with self.assertRaisesRegex(ValueError, "exactly"):
            links.resolve(1, Fraction(1, 3))


@unittest.skipUnless(
    importlib.util.find_spec("av") and shutil.which("ffmpeg") and shutil.which("ffprobe"),
    "Optional PyAV and FFmpeg/ffprobe required for real decoder test",
)
class RealRGBReplayTest(unittest.TestCase):
    def make_capture(self, root, codec="H264"):
        run = root / "recording"
        shutil.copytree(Path(__file__).parents[1] / "fixtures" / "capture-v1", run)
        fmt = "h264" if codec == "H264" else "hevc"
        encoded = root / f"test.{fmt}"
        encoders = subprocess.check_output(
            ["ffmpeg", "-hide_banner", "-encoders"], stderr=subprocess.DEVNULL
        )
        if (b"libx264" if codec == "H264" else b"libx265") not in encoders:
            self.skipTest("Requested FFmpeg encoder unavailable")
        encoder = (
            ["-c:v", "libx264"]
            if codec == "H264"
            else ["-c:v", "libx265", "-x265-params", "pools=1:frame-threads=1:log-level=error"]
        )
        subprocess.run(
            [
                "ffmpeg",
                "-nostdin",
                "-hide_banner",
                "-loglevel",
                "error",
                "-f",
                "lavfi",
                "-i",
                "testsrc2=size=64x48:rate=5",
                "-frames:v",
                "8",
                *encoder,
                "-bf",
                "2",
                "-g",
                "8",
                "-f",
                fmt,
                str(encoded),
            ],
            check=True,
        )

        def probe(mode, fields):
            return json.loads(
                subprocess.check_output(
                    [
                        "ffprobe",
                        "-v",
                        "error",
                        "-f",
                        fmt,
                        f"-show_{mode}",
                        "-show_entries",
                        fields,
                        "-of",
                        "json",
                        str(encoded),
                    ]
                )
            )[mode]

        packets = probe("packets", "packet=pos,size,flags")
        frames = probe("frames", "frame=pkt_pos,pict_type")
        self.assertIn("B", [f["pict_type"] for f in frames])
        order = [int(f["pkt_pos"]) for f in frames]
        self.assertNotEqual(order, sorted(order))
        pts = {position: 1000 + i * 12345 for i, position in enumerate(order)}
        data = encoded.read_bytes()
        first = data[: int(packets[0]["size"])]
        # Separate initial SPS/PPS as on-device config, keep SEI/IDR in the AU.
        nals = list(re.finditer(b"\x00\x00(?:\x00)?\x01", first))
        if codec == "H264":
            cut = next(m.start() for m in nals if first[m.end()] & 31 not in (7, 8))
        else:
            cut = next(m.start() for m in nals if (first[m.end()] >> 1) & 63 not in (32, 33, 34))
        self.assertGreater(cut, 0)
        config = first[:cut]
        (run / "video_config.bin").write_bytes(config)
        with (run / "video_clips.csv").open("w", newline="") as out:
            writer = csv.DictWriter(out, fieldnames=VIDEO_CLIP_FIELDS, lineterminator="\n")
            writer.writeheader()
            writer.writerow(
                dict(
                    id=0,
                    elapsed_ns=135,
                    segment=0,
                    codec=codec,
                    width=64,
                    height=48,
                    rotation_degrees=90,
                    offset=0,
                    bytes=len(config),
                )
            )
        with (run / "poses.csv").open(newline="") as stream:
            base = next(csv.DictReader(stream))
        with (run / "poses.csv").open("a", newline="") as stream:
            writer = csv.DictWriter(stream, POSE_FIELDS, lineterminator="\n")
            for i in range(len(order)):
                writer.writerow(
                    dict(base, id=i + 2, elapsed_ns=200 + i, frame_ns=60 + i, x=1 + i * 0.1)
                )
        with (
            (run / "video.csv").open("w", newline="") as index,
            (run / "video.bin").open("wb") as stream,
        ):
            writer = csv.DictWriter(index, VIDEO_FIELDS, lineterminator="\n")
            writer.writeheader()
            for i, packet in enumerate(packets):
                pos, size = int(packet["pos"]), int(packet["size"])
                display = order.index(pos)
                au = data[pos + (cut if i == 0 else 0) : pos + size]
                writer.writerow(
                    dict(
                        id=i,
                        clip_id=0,
                        elapsed_ns=200 + display,
                        frame_ns=60 + display,
                        segment=0,
                        pose_id="" if display == 2 else display + 2,
                        pts_us=pts[pos],
                        key_frame="true" if "K" in packet["flags"] else "false",
                        fx="" if display == 4 else 32,
                        fy="" if display == 4 else 32,
                        cx="" if display == 4 else 31.5,
                        cy="" if display == 4 else 23.5,
                        offset=stream.tell(),
                        bytes=len(au),
                    )
                )
                stream.write(au)
        marker = run / "complete.json"
        final = json.loads(marker.read_text())
        final.update(video_count=len(packets), pose_count=len(order) + 2, end_elapsed_ns=1000)
        marker.write_text(json.dumps(final))
        return run, encoded, order, pts

    def check_reordered_pixels(self, codec):
        import av

        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            run, encoded, order, pts = self.make_capture(root, codec)
            output = root / "replay"
            before = source_signature(run)
            report = decode_rgb(run, 0, output)
            self.assertEqual(
                (report["available"], report["decoded"], report["selected"]), (8, 8, 6)
            )
            self.assertEqual(report["excluded_no_pose"], 1)
            self.assertEqual(report["excluded_no_intrinsics"], 1)
            manifest = [
                json.loads(line) for line in (output / "images.jsonl").read_text().splitlines()
            ]
            images = manifest[1:-1]
            self.assertEqual(
                [x["pts_us"] for x in images],
                [pts[p] for i, p in enumerate(order) if i not in (2, 4)],
            )
            # Nontrivial translated camera poses and 90° display metadata; image remains coded 64x48.
            with av.open(str(encoded)) as container:
                for i, frame in enumerate(container.decode(video=0)):
                    entry = next((x for x in images if x["pts_us"] == pts[order[i]]), None)
                    if i in (2, 4):
                        self.assertIsNone(entry)
                        continue
                    self.assertAlmostEqual(entry["camera_to_anchor"][0][3], i * 0.1)
                    self.assertEqual(
                        (entry["width"], entry["height"], entry["rotation_degrees"]), (64, 48, 90)
                    )
                    expected = root / "expected.ppm"
                    write_ppm(frame, expected)
                    self.assertEqual(expected.read_bytes(), (output / entry["file"]).read_bytes())
                    expected.unlink()
            self.assertEqual(source_signature(run), before)
            with self.assertRaises(FileExistsError):
                decode_rgb(run, 0, output)

    def test_real_h264_b_frames_follow_original_pts_and_coded_pixels(self):
        self.check_reordered_pixels("H264")

    def test_real_h265_b_frames_follow_original_pts_and_coded_pixels(self):
        self.check_reordered_pixels("H265")

    def test_duplicate_pts_fail_closed_and_cleanup(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            run, _, _, _ = self.make_capture(root)
            path = run / "video.csv"
            with path.open(newline="") as stream:
                frames = list(csv.DictReader(stream))
            frames[1]["pts_us"] = frames[0]["pts_us"]
            with path.open("w", newline="") as stream:
                writer = csv.DictWriter(stream, VIDEO_FIELDS, lineterminator="\n")
                writer.writeheader()
                writer.writerows(frames)
            output = root / "replay"
            with self.assertRaisesRegex(ValueError, "Duplicate"):
                decode_rgb(run, 0, output)
            self.assertFalse(output.exists())


if __name__ == "__main__":
    unittest.main()
