import csv
import json
import shutil
import struct
import tempfile
import unittest
from pathlib import Path

from tools.capture.reader import (
    AUXILIARY_STREAMS,
    DEPTH_FIELDS,
    POSE_FIELDS,
    WIFI_FIELDS,
    camera_points,
    read_capture,
    write_frame_ply,
)


def write_rows(path, fields, records):
    with path.open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=fields, lineterminator="\n")
        writer.writeheader()
        writer.writerows(records)


class CaptureReaderTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        d = self.directory
        (d / "manifest.json").write_text(
            json.dumps(
                {
                    "schema_version": 1,
                    "run_id": "fixture",
                    "start_elapsed_ns": 100,
                    "start_wall_ms": 1000,
                    "mode": "STANDALONE",
                    "streams": {
                        k: "ENABLED"
                        for k in {"poses", "wifi", "raw_depth", "smoothed_depth"}
                        | AUXILIARY_STREAMS
                    },
                }
            )
        )
        # Same simple fixture and payload as the Kotlin writer test.
        write_rows(
            d / "poses.csv",
            POSE_FIELDS,
            [
                dict(
                    id=0,
                    elapsed_ns=110,
                    frame_ns=50,
                    segment=0,
                    tracking="TRACKING",
                    x=1,
                    y=2,
                    z=3,
                    qx=0,
                    qy=0,
                    qz=0,
                    qw=1,
                    anchor_x=1,
                    anchor_y=2,
                    anchor_z=3,
                    anchor_qx=0,
                    anchor_qy=0,
                    anchor_qz=0,
                    anchor_qw=1,
                ),
                dict(id=1, elapsed_ns=130, frame_ns=51, segment=0, tracking="PAUSED"),
            ],
        )
        write_rows(
            d / "wifi.csv",
            WIFI_FIELDS,
            [
                dict(
                    id=0,
                    elapsed_ns=120,
                    wall_ms=1001,
                    pose_id=0,
                    pose_age_ns=10,
                    network="UNVERIFIED",
                    rssi_dbm=-60,
                    frequency_mhz=5180,
                ),
                dict(id=1, elapsed_ns=140, wall_ms=1002, network="UNVERIFIED"),
            ],
        )
        base = dict(
            elapsed_ns=110,
            frame_ns=50,
            depth_ns=49,
            pose_id=0,
            segment=0,
            width=2,
            height=1,
            fx=2,
            fy=2,
            cx=1,
            cy=0.5,
            depth_bytes=4,
        )
        write_rows(
            d / "depth.csv",
            DEPTH_FIELDS,
            [
                dict(base, id=0, kind="RAW", offset=0, confidence_bytes=2),
                dict(base, id=1, kind="SMOOTHED", offset=6, confidence_bytes=0),
            ],
        )
        (d / "depth.bin").write_bytes(bytes((0xE8, 3, 0, 0, 255, 0, 0xE8, 3, 0, 0)))
        for key in AUXILIARY_STREAMS:
            (d / (key + ".jsonl")).touch()
        self.complete()

    def complete(self):
        (self.directory / "complete.json").write_text(
            json.dumps(
                {
                    "end_elapsed_ns": 150,
                    "reason": "STOPPED",
                    "pose_count": 2,
                    "wifi_count": 2,
                    "depth_count": 2,
                    "dropped_poses": 1,
                    "dropped_wifi": 0,
                    "dropped_depth": 2,
                    "dropped_raw_depth": 2,
                    "dropped_smoothed_depth": 0,
                    "aux_counts": {k: 0 for k in AUXILIARY_STREAMS},
                    "aux_drops": {k: 0 for k in AUXILIARY_STREAMS},
                }
            )
        )

    def test_shared_fixture_written_by_kotlin(self):
        fixture = Path(__file__).parents[1] / "fixtures" / "capture-v1"
        summary = read_capture(fixture)
        self.assertEqual(
            (summary["pose_count"], summary["wifi_count"], summary["depth_count"]), (2, 1, 1)
        )
        self.assertEqual(summary["stream_status"]["accelerometer"]["count"], 1)
        self.assertEqual(summary["stream_status"]["wifi_scan"]["count"], 1)
        self.assertEqual(summary["stream_status"]["feature_points"]["count"], 1)
        self.assertEqual(summary["stream_status"]["planes"]["count"], 1)
        self.assertEqual(summary["stream_status"]["video"]["count"], 1)
        self.assertEqual(summary["video_clip_count"], 1)
        self.assertNotIn("α", json.dumps(summary, ensure_ascii=False))
        output = self.directory / "shared.ply"
        write_frame_ply(fixture, 0, output, "anchor")
        self.assertIn("-0.5 0.25 -1 255", output.read_text())

    def test_timing_shared_fixture_and_privacy(self):
        fixture = Path(__file__).parents[1] / "fixtures" / "capture-v1"
        basic = read_capture(fixture)
        with_timing = read_capture(fixture, timing=True)
        timing = with_timing.pop("timing")
        self.assertEqual(with_timing, basic)
        self.assertEqual(timing["run_duration_ns"], 50)
        self.assertEqual(timing["tracked_pose_count"], 1)
        streams = timing["streams"]
        self.assertEqual(
            {k: v["count"] for k, v in streams.items()},
            {k: v["count"] for k, v in basic["stream_status"].items()},
        )
        self.assertEqual(streams["poses"]["first_offset_ns"], 10)
        self.assertEqual(streams["poses"]["last_offset_ns"], 30)
        self.assertEqual(streams["poses"]["span_ns"], 20)
        self.assertEqual(streams["poses"]["native"]["frame_ns"]["span"], 1)
        self.assertEqual(streams["accelerometer"]["native"]["sensor_ns"]["count"], 1)
        self.assertEqual(streams["wifi_scan"]["native"]["observed_us"]["count"], 1)
        self.assertIsNone(streams["smoothed_depth"]["span_ns"])
        for key in ("wifi", "raw_depth", "feature_points", "planes", "video"):
            self.assertEqual(
                streams[key]["pose_links"], {"resolved": 1, "absent": 0, "unresolved": 0}
            )
        self.assertNotIn("pts_us", streams["video"]["native"])
        self.assertEqual(timing["resolved_wifi_pose_age_ns"], {"count": 1, "min": 10, "max": 10})
        output = json.dumps(timing, ensure_ascii=False)
        for forbidden in ("α", "fixture", "synthetic", "ssid", "bssid", "wall_ms", "rssi_dbm"):
            self.assertNotIn(forbidden, output)

    def test_timing_preserves_delayed_write_order_without_probe_time_as_acquisition(self):
        directory = self.directory
        write_rows(
            directory / "wifi.csv",
            WIFI_FIELDS,
            [
                dict(
                    id=0,
                    elapsed_ns=140,
                    wall_ms=1001,
                    pose_id=0,
                    pose_age_ns=30,
                    network="VERIFIED",
                    ping_start_ns=141,
                    ping_end_ns=190,
                ),
                dict(
                    id=1,
                    elapsed_ns=120,
                    wall_ms=1002,
                    pose_id=0,
                    pose_age_ns=10,
                    network="UNVERIFIED",
                ),
                dict(id=2, elapsed_ns=120, wall_ms=1003, network="UNAVAILABLE"),
            ],
        )
        marker = directory / "complete.json"
        final = json.loads(marker.read_text())
        final.update(wifi_count=3, end_elapsed_ns=200)
        final["aux_counts"]["accelerometer"] = 3
        (directory / "accelerometer.jsonl").write_text(
            "".join(
                json.dumps(
                    {"id": i, "elapsed_ns": 150 + i, "sensor_ns": t, "values": [0.0, 1.0, 2.0]}
                )
                + "\n"
                for i, t in enumerate((9_123_456_789, 9_123_456_780, 9_123_456_780))
            )
        )
        marker.write_text(json.dumps(final))
        timing = read_capture(directory, timing=True)["timing"]
        self.assertEqual(
            timing["streams"]["accelerometer"]["native"]["sensor_ns"],
            {"count": 3, "span": 9, "file_order_decreases": 1, "adjacent_repeats": 1},
        )
        self.assertNotIn("9123456789", json.dumps(timing))
        wifi = timing["streams"]["wifi"]
        self.assertEqual(
            (wifi["first_offset_ns"], wifi["last_offset_ns"], wifi["span_ns"]), (20, 40, 20)
        )
        self.assertEqual((wifi["file_order_decreases"], wifi["adjacent_repeats"]), (1, 1))
        self.assertEqual(wifi["pose_links"], {"resolved": 2, "absent": 1, "unresolved": 0})
        self.assertEqual(timing["resolved_wifi_pose_age_ns"], {"count": 2, "min": 10, "max": 30})
        self.assertEqual(timing["run_duration_ns"], 100)

    def test_timing_only_counts_recoverable_prefix_and_unresolved_links(self):
        directory = self.directory
        (directory / "complete.json").unlink()
        (directory / "poses.csv").write_bytes(
            (directory / "poses.csv").read_bytes().splitlines(keepends=True)[0]
        )
        with (directory / "wifi.csv").open("ab") as stream:
            stream.write(b"2,9000,incomplete")
        # A scan with zero results is one delivered observation, but no native timestamp.
        (directory / "wifi_scan.jsonl").write_text(
            json.dumps(
                {
                    "id": 0,
                    "elapsed_ns": 120,
                    "batch_id": 0,
                    "observed_us": None,
                }
            )
            + "\n"
        )
        result = read_capture(directory, timing=True)
        timing, streams = result["timing"], result["timing"]["streams"]
        self.assertIn("wifi", result["cut_short_streams"])
        self.assertIsNone(timing["run_duration_ns"])
        self.assertEqual(streams["wifi"]["count"], 2)
        self.assertEqual(streams["wifi"]["last_offset_ns"], 40)
        self.assertEqual(
            streams["wifi"]["pose_links"], {"resolved": 0, "absent": 1, "unresolved": 1}
        )
        self.assertEqual(
            timing["resolved_wifi_pose_age_ns"], {"count": 0, "min": None, "max": None}
        )
        self.assertEqual(
            streams["raw_depth"]["pose_links"], {"resolved": 0, "absent": 0, "unresolved": 1}
        )
        self.assertEqual(streams["wifi_scan"]["count"], 1)
        self.assertEqual(streams["wifi_scan"]["native"]["observed_us"]["count"], 0)
        self.assertIsNone(streams["wifi_scan"]["native"]["observed_us"]["span"])

    def test_timing_disabled_unavailable_and_denied_sources(self):
        manifest = self.directory / "manifest.json"
        data = json.loads(manifest.read_text())
        data["streams"].update(
            barometer="DISABLED", tracking="UNAVAILABLE", wifi_scan="PERMISSION_DENIED"
        )
        manifest.write_text(json.dumps(data))
        result = read_capture(self.directory, timing=True)
        for key, status in (
            ("barometer", "DISABLED"),
            ("tracking", "UNAVAILABLE"),
            ("wifi_scan", "PERMISSION_DENIED"),
        ):
            self.assertEqual(result["stream_status"][key], {"state": status, "count": 0})
            self.assertIsNone(result["timing"]["streams"][key]["first_offset_ns"])

    def test_geometry_recovery_and_strict_validation(self):
        fixture = Path(__file__).parents[1] / "fixtures" / "capture-v1"
        target = self.directory / "geometry"
        shutil.copytree(fixture, target)
        points = target / "feature_points.bin"
        good = points.read_bytes()
        points.write_bytes(good + b"\x00")
        with self.assertRaisesRegex(ValueError, "Unindexed geometry"):
            read_capture(target)
        (target / "complete.json").unlink()
        result = read_capture(target)
        self.assertEqual(result["stream_status"]["feature_points"]["count"], 1)
        self.assertEqual(result["unindexed_geometry_bytes"]["feature_points"], 1)
        points.write_bytes(good[:-1])
        result = read_capture(target)
        self.assertEqual(result["stream_status"]["feature_points"]["count"], 0)
        self.assertEqual(result["stream_status"]["planes"]["count"], 1)
        self.assertIn("feature_points", result["cut_short_streams"])
        points.write_bytes(struct.pack("<4fi", 1, 2, 3, float("nan"), 7))
        self.assertEqual(read_capture(target)["stream_status"]["feature_points"]["count"], 0)
        points.write_bytes(good)
        pose_file = target / "poses.csv"
        pose_file.write_bytes(pose_file.read_bytes().splitlines(keepends=True)[0])
        result = read_capture(target)
        self.assertEqual(result["stream_status"]["feature_points"]["count"], 1)
        self.assertEqual(result["stream_status"]["planes"]["count"], 1)
        self.assertEqual(
            result["unresolved_pose_links"],
            {"wifi": 1, "depth": 1, "feature_points": 1, "planes": 1, "video": 1},
        )

    def test_geometry_wrong_pose_and_completion_counts(self):
        fixture = Path(__file__).parents[1] / "fixtures" / "capture-v1"
        target = self.directory / "geometry"
        shutil.copytree(fixture, target)
        index = target / "feature_points.csv"
        good = index.read_text()
        index.write_text(good.replace(",50,0,0,", ",51,0,0,"))
        with self.assertRaisesRegex(ValueError, "Wrong geometry pose"):
            read_capture(target)
        index.write_text(good)
        marker = target / "complete.json"
        final = json.loads(marker.read_text())
        final["geometry_counts"]["planes"] = 0
        marker.write_text(json.dumps(final))
        with self.assertRaisesRegex(ValueError, "Geometry completion count mismatch"):
            read_capture(target)

    def test_video_recovery_and_strict_counts(self):
        fixture = Path(__file__).parents[1] / "fixtures" / "capture-v1"
        target = self.directory / "video"
        shutil.copytree(fixture, target)
        data = target / "video.bin"
        good = data.read_bytes()
        data.write_bytes(good + b"extra")
        with self.assertRaisesRegex(ValueError, "Unindexed video"):
            read_capture(target)
        (target / "complete.json").unlink()
        summary = read_capture(target)
        self.assertEqual(summary["video_count"], 1)
        self.assertEqual(summary["unindexed_video_bytes"], 5)
        data.write_bytes(good[:-1])
        summary = read_capture(target)
        self.assertEqual(summary["video_count"], 0)
        self.assertIn("video", summary["cut_short_streams"])
        data.write_bytes(good)
        (target / "video_config.bin").unlink()
        summary = read_capture(target)
        self.assertEqual(summary["video_clip_count"], 0)
        self.assertEqual(summary["video_count"], 0)
        self.assertEqual(summary["stream_status"]["planes"]["count"], 1)

    def test_video_keyframe_clip_and_marker_validation(self):
        fixture = Path(__file__).parents[1] / "fixtures" / "capture-v1"
        target = self.directory / "video"
        shutil.copytree(fixture, target)
        index = target / "video.csv"
        good = index.read_text()
        index.write_text(good.replace(",true,", ",false,"))
        with self.assertRaisesRegex(ValueError, "without keyframe"):
            read_capture(target)
        index.write_text(good.replace("0,0,140,", "0,1,140,"))
        with self.assertRaisesRegex(ValueError, "clip reference"):
            read_capture(target)
        index.write_text(good)
        manifest = target / "manifest.json"
        declared = json.loads(manifest.read_text())
        declared["streams"]["video"] = "DISABLED"
        manifest.write_text(json.dumps(declared))
        with self.assertRaisesRegex(ValueError, "clip start or source"):
            read_capture(target)
        declared["streams"]["video"] = "ENABLED"
        manifest.write_text(json.dumps(declared))
        marker = target / "complete.json"
        final = json.loads(marker.read_text())
        final["video_count"] = 0
        marker.write_text(json.dumps(final))
        with self.assertRaisesRegex(ValueError, "Video completion count mismatch"):
            read_capture(target)

    def test_complete_reconstruction_and_counts(self):
        summary = read_capture(self.directory)
        self.assertEqual(
            summary.pop("stream_status")["raw_depth"], {"state": "ENABLED", "count": 1}
        )
        self.assertEqual(summary.pop("aux_drops"), {k: 0 for k in AUXILIARY_STREAMS})
        self.assertEqual(
            summary,
            {
                "complete": True,
                "pose_count": 2,
                "wifi_count": 2,
                "depth_count": 2,
                "unindexed_depth_bytes": 0,
                "dropped_poses": 1,
                "dropped_wifi": 0,
                "dropped_depth": 2,
                "dropped_raw_depth": 2,
                "dropped_smoothed_depth": 0,
                "reason": "STOPPED",
            },
        )
        output = self.directory / "frame.ply"
        write_frame_ply(self.directory, 0, output)
        text = output.read_text()
        self.assertIn("element vertex 1", text)
        self.assertIn("-0.5 0.25 -1 255", text)
        anchor = self.directory / "anchor.ply"
        write_frame_ply(self.directory, 0, anchor, "anchor")
        self.assertIn("-0.5 0.25 -1 255", anchor.read_text())
        world = self.directory / "world.ply"
        write_frame_ply(self.directory, 0, world, "world")
        self.assertIn("0.5 2.25 2 255", world.read_text())
        self.assertEqual(list(camera_points(b"\xe8\x03", b"\x00", 1, 1, 1, 1, 0, 0)), [])

    def test_unknown_stream_and_storage_full_marker(self):
        manifest = self.directory / "manifest.json"
        data = json.loads(manifest.read_text())
        data["streams"]["future_sensor"] = "UNAVAILABLE"
        manifest.write_text(json.dumps(data))
        complete = self.directory / "complete.json"
        final = json.loads(complete.read_text())
        final["reason"] = "STORAGE_FULL"
        complete.write_text(json.dumps(final))
        result = read_capture(self.directory)
        self.assertEqual(result["unrecognized_streams"], ["future_sensor"])
        self.assertEqual(result["reason"], "STORAGE_FULL")
        self.assertTrue(result["complete"])

    def test_truncated_payload_recover_only_complete_prefix(self):
        d = self.directory
        raw = (d / "depth.bin").read_bytes()
        (d / "depth.bin").write_bytes(raw[:-2])
        with self.assertRaisesRegex(ValueError, "Truncated depth"):
            read_capture(d)
        (d / "complete.json").unlink()
        info = read_capture(d)
        self.assertFalse(info["complete"])
        self.assertEqual(info["depth_count"], 1)
        self.assertEqual(info["unindexed_depth_bytes"], 2)

    def test_torn_csv_and_unindexed_bytes(self):
        d = self.directory
        (d / "complete.json").unlink()
        with (d / "wifi.csv").open("ab") as out:
            out.write(b"2,not complete")
        with (d / "depth.bin").open("ab") as out:
            out.write(b"\x11")
        info = read_capture(d)
        self.assertEqual(info["wifi_count"], 2)
        self.assertEqual(info["unindexed_depth_bytes"], 1)
        self.complete()
        with self.assertRaisesRegex(ValueError, "truncated row"):
            read_capture(d)

    def test_interrupted_cross_file_missing_pose_recover_prefix(self):
        d = self.directory
        pose_file = d / "poses.csv"
        header = pose_file.read_bytes().splitlines(keepends=True)[0]
        pose_file.write_bytes(header)
        with self.assertRaisesRegex(ValueError, "Invalid Wi-Fi pose reference"):
            read_capture(d)
        (d / "complete.json").unlink()
        result = read_capture(d)
        self.assertFalse(result["complete"])
        self.assertEqual(
            (result["pose_count"], result["wifi_count"], result["depth_count"]), (0, 2, 2)
        )
        self.assertEqual(result["unindexed_depth_bytes"], 0)
        self.assertEqual(result["unresolved_pose_links"], {"wifi": 1, "depth": 2})
        write_frame_ply(d, 0, d / "camera.ply")
        with self.assertRaisesRegex(ValueError, "no recoverable associated pose"):
            write_frame_ply(d, 0, d / "world.ply", "world")

    def test_reject_invalid_reference_and_bad_completion(self):
        d = self.directory
        p = d / "wifi.csv"
        valid = p.read_text()
        p.write_text(valid.replace("0,120,1001,0,10,", "0,120,1001,0,11,"))
        with self.assertRaisesRegex(ValueError, "Wrong Wi-Fi pose age"):
            read_capture(d)
        p.write_text(valid)
        finish = d / "complete.json"
        final = json.loads(finish.read_text())
        final["wifi_count"] = 1
        finish.write_text(json.dumps(final))
        with self.assertRaisesRegex(ValueError, "wifi_count mismatch"):
            read_capture(d)

    def test_reject_depth_bad_size_or_frame(self):
        d = self.directory
        p = d / "depth.csv"
        valid = p.read_text()
        p.write_text(valid.replace(",RAW,2,1,", ",RAW,100000000,1,"))
        with self.assertRaisesRegex(ValueError, "Invalid depth length"):
            read_capture(d)
        p.write_text(valid.replace(",110,50,49,0,", ",110,51,49,0,"))
        with self.assertRaisesRegex(ValueError, "associated pose frame differ"):
            read_capture(d)
        p.write_text(valid.replace(",110,50,49,0,0,", ",110,50,49,0,1,"))
        with self.assertRaisesRegex(ValueError, "associated pose segment differ"):
            read_capture(d)

    def test_depth_without_poses_and_source_status(self):
        d = self.directory
        path = d / "manifest.json"
        manifest = json.loads(path.read_text())
        manifest["streams"].update(poses="DISABLED", wifi="PERMISSION_DENIED")
        path.write_text(json.dumps(manifest))
        write_rows(d / "poses.csv", POSE_FIELDS, [])
        write_rows(d / "wifi.csv", WIFI_FIELDS, [])
        index = d / "depth.csv"
        with index.open() as stream:
            records = list(csv.DictReader(stream))
        for row in records:
            row["pose_id"] = ""
        write_rows(index, DEPTH_FIELDS, records)
        marker = d / "complete.json"
        final = json.loads(marker.read_text())
        final.update(pose_count=0, wifi_count=0, dropped_poses=0)
        marker.write_text(json.dumps(final))
        summary = read_capture(d)
        self.assertEqual(summary["stream_status"]["poses"], {"state": "DISABLED", "count": 0})
        self.assertEqual(
            summary["stream_status"]["wifi"], {"state": "PERMISSION_DENIED", "count": 0}
        )
        write_frame_ply(d, 0, d / "local.ply")
        self.assertIn("-0.5 0.25 -1 255", (d / "local.ply").read_text())
        with self.assertRaisesRegex(ValueError, "no associated pose"):
            write_frame_ply(d, 0, d / "world.ply", "world")
        manifest["streams"]["raw_depth"] = "UNAVAILABLE"
        path.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, "inactive source"):
            read_capture(d)

    def test_auxiliary_count_unicode_escape_and_recovery(self):
        d = self.directory
        path = d / "wifi_scan.jsonl"
        record = {
            "id": 0,
            "elapsed_ns": 140,
            "batch_id": 1,
            "observed_us": 120,
            "ssid": 'synthetic, "line\nnext" 日本語',
            "ssid_encoding": "TEXT",
            "bssid": None,
            "frequency_mhz": 5180,
            "rssi_dbm": -63,
            "capabilities": None,
        }
        path.write_text(json.dumps(record) + "\n")
        marker = d / "complete.json"
        final = json.loads(marker.read_text())
        final["aux_counts"]["wifi_scan"] = 1
        final["aux_drops"]["wifi_scan"] = 2
        marker.write_text(json.dumps(final))
        result = read_capture(d)
        self.assertEqual(result["stream_status"]["wifi_scan"], {"state": "ENABLED", "count": 1})
        self.assertEqual(result["aux_drops"]["wifi_scan"], 2)
        self.assertNotIn("synthetic", json.dumps(result))
        with path.open("ab") as stream:
            stream.write(b'{"id":1')
        with self.assertRaisesRegex(ValueError, "Truncated auxiliary"):
            read_capture(d)
        marker.unlink()
        self.assertEqual(read_capture(d)["stream_status"]["wifi_scan"]["count"], 1)

    def test_inactive_aux_and_invalid_sensor(self):
        d = self.directory
        path = d / "accelerometer.jsonl"
        record = {"id": 0, "elapsed_ns": 140, "sensor_ns": 130, "values": [1, 2], "accuracy": None}
        path.write_text(json.dumps(record) + "\n")
        with self.assertRaisesRegex(ValueError, "Invalid motion"):
            read_capture(d)
        record["values"].append(3)
        path.write_text(json.dumps(record) + "\n")
        manifest = d / "manifest.json"
        info = json.loads(manifest.read_text())
        info["streams"]["accelerometer"] = "DISABLED"
        manifest.write_text(json.dumps(info))
        with self.assertRaisesRegex(ValueError, "inactive source"):
            read_capture(d)

    def test_interrupted_zero_padded_and_invalid_tails(self):
        d = self.directory
        csv_file = d / "wifi.csv"
        aux = d / "accelerometer.jsonl"
        aux.write_text(
            json.dumps(
                {
                    "id": 0,
                    "elapsed_ns": 140,
                    "sensor_ns": 130,
                    "values": [1, 2, 3],
                    "accuracy": None,
                }
            )
            + "\n"
        )
        csv_valid = csv_file.read_bytes()
        aux_valid = aux.read_bytes()
        marker = d / "complete.json"
        final = json.loads(marker.read_text())
        final["aux_counts"]["accelerometer"] = 1
        marker.write_text(json.dumps(final))
        for csv_tail, aux_tail in (
            (bytes(20_000), bytes(20_000)),
            (b"bad,row\n", b"not-json\n"),
            (b"2,invalid,1000,,,,,,,,,,,,,,,,,,,,\n", b'{"id":1,"elapsed_ns":-1}\n'),
        ):
            with self.subTest(tail=repr(csv_tail[:16])):
                csv_file.write_bytes(csv_valid + csv_tail)
                aux.write_bytes(aux_valid + aux_tail)
                marker.write_text(json.dumps(final))
                with self.assertRaises((ValueError, csv.Error)):
                    read_capture(d)
                marker.unlink()
                result = read_capture(d)
                self.assertEqual(result["wifi_count"], 2)
                self.assertEqual(result["stream_status"]["accelerometer"]["count"], 1)
                self.assertEqual(result["pose_count"], 2)
                self.assertEqual(result["depth_count"], 2)
                self.assertEqual(result["cut_short_streams"], ["accelerometer", "wifi"])

    def test_native_scan_channel_and_bias_metadata(self):
        d = self.directory
        (d / "complete.json").unlink()
        scan = {
            "id": 0,
            "elapsed_ns": 140,
            "batch_id": 1,
            "observed_us": 120,
            "ssid": "ff00",
            "ssid_encoding": "HEX",
            "bssid": None,
            "channel_width": 2,
            "center_freq0_mhz": 5210,
            "center_freq1_mhz": 0,
            "wifi_standard": 6,
        }
        (d / "wifi_scan.jsonl").write_text(json.dumps(scan) + "\n")
        sensor = {"id": 0, "elapsed_ns": 140, "sensor_ns": 130, "values": [1, 2, 3, 0.1, 0.2, 0.3]}
        (d / "gyroscope_uncalibrated.jsonl").write_text(json.dumps(sensor) + "\n")
        identity = {"id": 0, "elapsed_ns": 140, "state": "DISCONNECTED"}
        (d / "connected_identity.jsonl").write_text(json.dumps(identity) + "\n")
        result = read_capture(d)
        for key in ("wifi_scan", "gyroscope_uncalibrated", "connected_identity"):
            self.assertEqual(result["stream_status"][key]["count"], 1)
        scan["ssid"] = "not-hex"
        (d / "wifi_scan.jsonl").write_text(json.dumps(scan) + "\n")
        self.assertIn("wifi_scan", read_capture(d)["cut_short_streams"])
