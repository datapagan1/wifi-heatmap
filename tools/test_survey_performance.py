import csv
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from survey_performance import battery, main, metrics


class TestPerformance(unittest.TestCase):
    def test_battery_and_unavailable(self):
        result = battery("  level: 50\n  scale: 100\n  temperature: 326\n  USB powered: false\n")
        self.assertEqual(result["battery_pct"], 50)
        self.assertEqual(result["battery_temp_c"], 32.6)
        self.assertFalse(result["powered"])
        self.assertIsNone(result["charge_counter_uah"])
        self.assertTrue(all(v is None for v in battery("Permission denial").values()))

    def test_aggregate_fields_do_not_copy_raw_input(self):
        sample = metrics({
            "battery": "level: 75\nscale: 100\nCharge counter: 4000000\nAC powered: true",
            "thermal": "Thermal Status: 2\nprivate sensor: secret",
            "memory": "TOTAL PSS: 123,456 TOTAL RSS: 200000\nprivate-path",
            "gfx": "Total frames rendered: 360\nJanky frames: 14 (3.9%)\n50th percentile: 8ms\n95th percentile: 22ms\n99th percentile: 80ms",
            "disk": "Filesystem 1K-blocks Used Available Use% Mounted on\n/dev/block/dm-1 100000 40000 60000 40% /data",
        })
        self.assertEqual(sample["app_pss_kib"], 123456)
        self.assertEqual(sample["thermal_status"], 2)
        self.assertEqual(sample["ui_janky_frames"], 14)
        self.assertEqual(sample["ui_p95_ms"], 22)
        self.assertEqual(sample["data_available_kib"], 60000)
        self.assertTrue(sample["powered"])
        self.assertNotIn("secret", str(sample))
        self.assertNotIn("private-path", str(sample))

    def test_android_10_summary_and_bind_mount(self):
        for swap in ("TOTAL SWAP PSS:", "TOTAL SWAP (KB):"):
            sample = metrics({
                "battery": "", "thermal": "", "gfx": "",
                "memory": f"App Summary\n  TOTAL: 123456       {swap} 45",
                "disk": "Filesystem 1K-blocks Used Available Use% Mounted on\n"
                        "/dev/block/dm-1 100000 40000 60000 40% /data/user/0",
            })
            self.assertEqual(sample["app_pss_kib"], 123456)
            self.assertEqual(sample["data_available_kib"], 60000)

    def test_ambiguous_disk_and_unrelated_total_not_misread(self):
        sample = metrics({
            "battery": "", "thermal": "", "gfx": "",
            "memory": "TOTAL: 123456 other data: 45",
            "disk": "/dev/block/dm-1 100000 40000 60000 40% /data/user/0\n"
                    "/dev/block/dm-2 200000 40000 160000 20% /data/user/10",
        })
        self.assertIsNone(sample["app_pss_kib"])
        self.assertIsNone(sample["data_available_kib"])

    def test_build_type_and_partial_csv_preserved(self):
        empty = dict.fromkeys(("battery", "thermal", "memory", "gfx", "disk"), "")
        first = metrics({**empty, "memory": "TOTAL PSS: 100"})
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "trial.csv"
            with patch("sys.argv", ["survey_performance", str(out), "--build-type", "debug",
                                    "--samples", "2", "--interval", "1"]), \
                 patch("survey_performance.collect", side_effect=[first, metrics(empty)]), \
                 patch("survey_performance.time.sleep"):
                with self.assertRaisesRegex(SystemExit, "Previously collected 1 rows are kept"):
                    main()
            with out.open(newline="") as stream:
                rows = list(csv.DictReader(stream))
            self.assertEqual(len(rows), 1)
            self.assertEqual(rows[0]["build_type"], "debug")
            self.assertEqual(rows[0]["app_pss_kib"], "100")

    def test_missing_fields_remain_blank(self):
        result = metrics(dict.fromkeys(("battery", "thermal", "memory", "gfx", "disk"), ""))
        self.assertTrue(all(value is None for value in result.values()))
