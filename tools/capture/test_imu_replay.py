import hashlib
import json
from pathlib import Path
import shutil
import tempfile
import unittest

from tools.capture.imu_replay import imu_replay, write_index


FIXTURE = Path(__file__).parents[1] / "fixtures" / "capture-v1"


class IMUReplayTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.run = self.root / "capture"
        shutil.copytree(FIXTURE, self.run)
        self.index = self.root / "imu.jsonl"

    def stream(self, key, times):
        values = (
            [0.0, 0.0, 9.81, 0.0, 0.0, 0.0] if key.endswith("_uncalibrated") else [1.0, 2.0, 3.0]
        )
        records = [
            dict(id=i, elapsed_ns=a, sensor_ns=t, values=values, accuracy=3)
            for i, (t, a) in enumerate(times)
        ]
        (self.run / (key + ".jsonl")).write_text("".join(json.dumps(r) + "\n" for r in records))
        marker = self.run / "complete.json"
        if marker.exists():
            final = json.loads(marker.read_text())
            final["aux_counts"][key] = len(records)
            final["end_elapsed_ns"] = max(
                final["end_elapsed_ns"], *(r["elapsed_ns"] for r in records)
            )
            marker.write_text(json.dumps(final))

    def test_native_order_offsets_hashes_and_discontinuities(self):
        self.stream(
            "accelerometer",
            [
                (110, 115),
                (130, 145),
                (130, 150),
                (125, 160),
                (140, 155),
                (170, 160),
                (300, 305),
                (310, 315),
            ],
        )
        self.stream("gyroscope", [(120, 150), (140, 141), (310, 312)])
        before = {p.name: p.read_bytes() for p in self.run.iterdir() if p.is_file()}
        result = write_index(self.run, self.index, "accelerometer", "gyroscope", max_gap_ns=100)
        self.assertEqual(
            result["by_source"]["accelerometer"],
            dict(available=8, selected=5, gaps=1, excluded_nonfresh=2, excluded_clock=1),
        )
        rows = [json.loads(line) for line in self.index.read_text().splitlines()]
        self.assertEqual(
            [r["sensor_ns"] for r in rows[1:-1]], [110, 120, 130, 140, 140, 300, 310, 310]
        )
        accel = [r for r in rows[1:-1] if r["source"] == "accelerometer"]
        self.assertEqual([r["id"] for r in accel], [0, 1, 4, 6, 7])
        self.assertEqual([r["epoch"] for r in accel], [0, 0, 1, 2, 2])
        self.assertEqual([r["break_before"] for r in accel], [True, False, True, True, False])
        header, summary = rows[0], rows[-1]
        self.assertEqual(header["pose_association"], "none")
        self.assertEqual(summary["overlap_ns"], [120, 310])
        self.assertEqual(
            header["source_files"]["accelerometer.jsonl"]["sha256"],
            hashlib.sha256(before["accelerometer.jsonl"]).hexdigest(),
        )
        for row in rows[1:-1]:
            data = before[row["source"] + ".jsonl"]
            original = json.loads(data[row["offset"] : row["offset"] + row["bytes"]])
            self.assertEqual(original["id"], row["id"])
            self.assertEqual(original["sensor_ns"], row["sensor_ns"])
            self.assertNotIn("values", row)
        self.assertEqual(
            before, {p.name: p.read_bytes() for p in self.run.iterdir() if p.is_file()}
        )
        with self.assertRaises(FileExistsError):
            write_index(self.run, self.index, "accelerometer", "gyroscope")

    def test_explicit_uncalibrated_pair_no_substitution_and_no_overlap(self):
        self.stream("gyroscope", [(150, 200), (160, 204)])
        self.stream("accelerometer_uncalibrated", [(110, 115), (120, 125)])
        with self.assertRaisesRegex(ValueError, "no recorded"):
            write_index(
                self.run, self.index, "accelerometer_uncalibrated", "gyroscope_uncalibrated"
            )
        self.assertFalse(self.index.exists())
        report = write_index(self.run, self.index, "accelerometer_uncalibrated", "gyroscope")
        self.assertFalse(report["overlap_available"])
        header = json.loads(self.index.read_text().splitlines()[0])
        self.assertEqual(header["sources"]["accelerometer_uncalibrated"]["native_components"], 6)
        self.assertNotIn("accelerometer", header["sources"])

    def test_recovered_prefix_and_mutation_refusal(self):
        self.stream("gyroscope", [(120, 140), (140, 145)])
        self.stream("accelerometer", [(130, 140), (150, 155)])
        (self.run / "complete.json").unlink()
        with (self.run / "accelerometer.jsonl").open("ab") as stream:
            stream.write(b'{"id":2')
        result = write_index(self.run, self.index, "accelerometer", "gyroscope")
        self.assertFalse(result["capture_complete"])
        self.assertEqual(result["by_source"]["accelerometer"]["selected"], 2)
        with self.assertRaisesRegex(ValueError, "changed"):
            with imu_replay(self.run, "accelerometer", "gyroscope") as (samples, _):
                list(samples)
                with (self.run / "gyroscope.jsonl").open("a") as stream:
                    stream.write("\n")

    def test_bad_clock_all_refused_and_incomplete_consumption(self):
        self.stream("gyroscope", [(120, 140), (140, 145)])
        self.stream("accelerometer", [(150, 140), (90, 145)])
        with self.assertRaisesRegex(ValueError, "No accepted"):
            write_index(self.run, self.index, "accelerometer", "gyroscope")
        self.assertFalse(self.index.exists())
        self.stream("accelerometer", [(130, 140), (150, 155)])
        with self.assertRaisesRegex(ValueError, "Consume"):
            with imu_replay(self.run, "accelerometer", "gyroscope") as (samples, _):
                next(samples)


if __name__ == "__main__":
    unittest.main()
