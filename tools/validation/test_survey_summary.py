import csv
import io
import json
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

from .survey_performance import FIELDS
from .survey_summary import main, summarize


class TestSurveySummary(unittest.TestCase):
    def test_summarizes_peaks_battery_thermal_and_valid_hwui_deltas(self):
        rows = [
            {
                "build_type": "non-debuggable",
                "collection_mode": "survey",
                "elapsed_s": "0",
                "sample_end_s": "1",
                "battery_pct": "90",
                "powered": "false",
                "thermal_status": "1",
                "app_pss_kib": "100",
                "app_rss_kib": "200",
                "app_java_heap_alloc_kib": "30",
                "app_native_heap_alloc_kib": "40",
                "ui_frames": "10",
                "ui_janky_frames": "2",
            },
            {
                "build_type": "non-debuggable",
                "collection_mode": "survey",
                "elapsed_s": "60",
                "sample_end_s": "61",
                "battery_pct": "87",
                "powered": "false",
                "thermal_status": "3",
                "app_pss_kib": "150",
                "app_rss_kib": "250",
                "app_java_heap_alloc_kib": "50",
                "app_native_heap_alloc_kib": "60",
                "ui_frames": "30",
                "ui_janky_frames": "5",
            },
        ]
        result = summarize(rows)
        self.assertEqual("non-debuggable", result["build_type"])
        self.assertEqual(61, result["duration_s"])
        self.assertEqual(150, result["sampled_peak_pss_kib"])
        self.assertEqual(250, result["sampled_peak_rss_kib"])
        self.assertEqual(50, result["sampled_peak_java_heap_alloc_kib"])
        self.assertEqual(60, result["sampled_peak_native_heap_alloc_kib"])
        self.assertEqual(3, result["battery_drop_pct_points"])
        self.assertEqual(3, result["thermal_peak"])
        self.assertEqual(20, result["hwui_frames_delta"])
        self.assertEqual(3, result["hwui_janky_frames_delta"])

    def test_missing_power_or_charging_anywhere_invalidates_battery_drop(self):
        for power in ("true", "", None):
            rows = self.rows()
            rows[1]["powered"] = power
            self.assertIsNone(summarize(rows)["battery_drop_pct_points"])

    def rows(self):
        return [
            dict(
                build_type="debug",
                collection_mode="survey",
                elapsed_s=i,
                sample_end_s=i + 0.1,
                ui_frames=10 * i,
                ui_janky_frames=i,
                powered="False",
                battery_pct=80 - i,
            )
            for i in range(3)
        ]

    def test_missing_reset_or_inconsistent_frames_invalidate_both_deltas(self):
        for field, value in (
            ("ui_frames", ""),
            ("ui_frames", 25),
            ("ui_janky_frames", 4),
            ("ui_frames", 0),
            ("ui_frames", "1.5"),
        ):
            rows = self.rows()
            rows[1][field] = value
            result = summarize(rows)
            self.assertIsNone(result["hwui_frames_delta"])
            self.assertIsNone(result["hwui_janky_frames_delta"])

    def test_collector_csv_keeps_zero_and_does_not_copy_free_text(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "fixture.csv"
            with path.open("w", newline="") as stream:
                writer = csv.DictWriter(stream, [*FIELDS, "note"])
                writer.writeheader()
                for row in self.rows():
                    writer.writerow(
                        dict(row, note="private fixture", ui_p95_ms=16, thermal_status=0)
                    )
            output = io.StringIO()
            with patch("sys.argv", ["survey_summary", str(path)]), redirect_stdout(output):
                main()
            self.assertNotIn("private fixture", output.getvalue())
            result = json.loads(output.getvalue())
            self.assertEqual(0, result["thermal_peak"])
            self.assertEqual(16, result["max_sampled_hwui_p95_ms"])
            self.assertEqual(3, result["samples"])

    def test_one_sample_is_not_a_zero_delta(self):
        result = summarize(self.rows()[:1])
        self.assertIsNone(result["battery_drop_pct_points"])
        self.assertIsNone(result["hwui_frames_delta"])
        self.assertIsNone(result["sampled_peak_pss_kib"])

    def test_rejects_mixed_builds_and_overlapping_or_incomplete_timing(self):
        for field, value in (
            ("build_type", "non-debuggable"),
            ("elapsed_s", 0),
            ("sample_end_s", ""),
            ("elapsed_s", "nan"),
        ):
            rows = self.rows()
            rows[1][field] = value
            with self.assertRaises(ValueError):
                summarize(rows)
        with self.assertRaises(ValueError):
            summarize([])


if __name__ == "__main__":
    unittest.main()
