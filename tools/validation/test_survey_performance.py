import csv
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from . import survey_performance
from .survey_performance import PACKAGE, battery, collect, main, metrics, process_memory


class TestPerformance(unittest.TestCase):
    def test_battery_and_unavailable(self):
        result = battery("  level: 50\n  scale: 100\n  temperature: 326\n  USB powered: false\n")
        self.assertEqual(result["battery_pct"], 50)
        self.assertEqual(result["battery_temp_c"], 32.6)
        self.assertIsNone(result["powered"])
        self.assertIsNone(result["charge_counter_uah"])
        self.assertTrue(all(v is None for v in battery("Permission denial").values()))

    def test_powered_requires_complete_power_state(self):
        all_off = "AC powered: false\nUSB powered: false\nWireless powered: false"
        self.assertIs(battery(all_off)["powered"], False)
        self.assertTrue(battery(all_off + "\nDock powered: true")["powered"])
        self.assertIsNone(battery(all_off + "\nDock powered: unknown")["powered"])

    def test_battery_metrics_are_unavailable_when_updates_are_stopped(self):
        text = (
            "level: 50\nscale: 100\ntemperature: 300\nCharge counter: 4000\n"
            "AC powered: false\nUSB powered: false\nWireless powered: false\n"
            "(UPDATES STOPPED -- use dumpsys battery reset to restart)"
        )
        self.assertTrue(all(value is None for value in battery(text).values()))

    def test_aggregate_fields_do_not_copy_raw_input(self):
        sample = metrics(
            {
                "battery": "level: 75\nscale: 100\nCharge counter: 4000000\nAC powered: true",
                "thermal": "Thermal Status: 2\nprivate sensor: secret",
                "memory": "TOTAL PSS: 123,456 TOTAL RSS: 200000\nprivate-path",
                "gfx": "Total frames rendered: 360\nJanky frames: 14 (3.9%)\n50th percentile: 8ms\n95th percentile: 22ms\n99th percentile: 80ms",
                "disk": "Filesystem 1K-blocks Used Available Use% Mounted on\n/dev/block/dm-1 100000 40000 60000 40% /data",
            }
        )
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
            sample = metrics(
                {
                    "battery": "",
                    "thermal": "",
                    "gfx": "",
                    "memory": f"App Summary\n  TOTAL: 123456       {swap} 45",
                    "disk": "Filesystem 1K-blocks Used Available Use% Mounted on\n"
                    "/dev/block/dm-1 100000 40000 60000 40% /data/user/0",
                }
            )
            self.assertEqual(sample["app_pss_kib"], 123456)
            self.assertEqual(sample["data_available_kib"], 60000)

    def test_ambiguous_disk_and_unrelated_total_not_misread(self):
        sample = metrics(
            {
                "battery": "",
                "thermal": "",
                "gfx": "",
                "memory": "TOTAL: 123456 other data: 45",
                "disk": "/dev/block/dm-1 100000 40000 60000 40% /data/user/0\n"
                "/dev/block/dm-2 200000 40000 160000 20% /data/user/10",
            }
        )
        self.assertIsNone(sample["app_pss_kib"])
        self.assertIsNone(sample["data_available_kib"])

    def test_heap_alloc_is_not_resident_or_heap_size(self):
        older = f"""** MEMINFO in pid 123 [{PACKAGE}] **
                 Pss Private Private SwapPss Heap Heap Heap
               Total Dirty Clean Dirty Size Alloc Free
 Native Heap    10468 10408 0 0 20480 14462 6017
 Dalvik Heap    34340 33816 0 0 62436 53883 8553
 App Summary
 Java Heap: 32222
 Native Heap: 10000
 TOTAL: 123456 TOTAL SWAP (KB): 45
 """
        newer = f"""** MEMINFO in pid 123 [{PACKAGE}] **
                 Pss Private Private SwapPss Rss Heap Heap Heap
               Total Dirty Clean Dirty Total Size Alloc Free
 Native Heap    394 268 64 17440 4264 29416 18128 8040
 Dalvik Heap    650 500 50 0 720 40960 30720 10000
 App Summary
 Java Heap: 8112 9000
 Native Heap: 4264 9000
 TOTAL PSS: 100000 TOTAL RSS: 200000
 """
        a, b = process_memory(older), process_memory(newer)
        self.assertEqual(a["app_java_heap_alloc_kib"], 53883)
        self.assertEqual(a["app_native_heap_alloc_kib"], 14462)
        self.assertEqual(a["app_java_resident_kib"], 32222)
        self.assertEqual(a["app_pss_kib"], 123456)
        self.assertIsNone(a["app_rss_kib"])
        self.assertEqual(b["app_java_heap_alloc_kib"], 30720)
        self.assertEqual(b["app_native_heap_alloc_kib"], 18128)
        self.assertEqual(b["app_native_resident_kib"], 4264)
        self.assertEqual(b["app_rss_kib"], 200000)
        unknown = newer.replace("Size Alloc Free", "Size Other Free")
        self.assertIsNone(process_memory(unknown)["app_java_heap_alloc_kib"])
        invalid = newer.replace("40960 30720 10000", "40960 , 10000")
        self.assertIsNone(process_memory(invalid)["app_java_heap_alloc_kib"])

    def test_main_process_only_and_no_pid(self):
        worker = f"** MEMINFO in pid 123 [{PACKAGE}:worker] **\nTOTAL PSS: 42\n"
        main_process = f"** MEMINFO in pid 456 [{PACKAGE}] **\nTOTAL PSS: 1000\n"
        result = process_memory(worker + main_process + worker)
        self.assertEqual(result["app_pss_kib"], 1000)
        self.assertNotIn("456", str(result))
        self.assertTrue(all(v is None for v in process_memory(worker).values()))
        self.assertTrue(
            all(v is None for v in process_memory(main_process + main_process).values())
        )

    def test_fast_memory_mode_uses_only_one_read_only_query(self):
        with patch.object(survey_performance, "adb", return_value="TOTAL PSS: 100") as adb:
            self.assertEqual(collect(True)["app_pss_kib"], 100)
            adb.assert_called_once_with("dumpsys", "meminfo", PACKAGE)
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "memory.csv"
            with (
                patch(
                    "sys.argv",
                    [
                        "survey_performance",
                        str(out),
                        "--build-type",
                        "debug",
                        "--samples",
                        "1",
                        "--interval",
                        "0.25",
                        "--memory-only",
                    ],
                ),
                patch.object(
                    survey_performance,
                    "collect",
                    return_value=metrics(
                        dict(battery="", thermal="", memory="TOTAL PSS: 100", gfx="", disk="")
                    ),
                ) as sampled,
            ):
                main()
            sampled.assert_called_once_with(True)
            with out.open(newline="") as stream:
                row = next(csv.DictReader(stream))
            self.assertEqual(row["collection_mode"], "memory")
            self.assertGreaterEqual(float(row["sample_end_s"]), float(row["elapsed_s"]))
            self.assertEqual(row["battery_pct"], "")

    def test_build_type_and_partial_csv_preserved(self):
        empty = dict.fromkeys(("battery", "thermal", "memory", "gfx", "disk"), "")
        first = metrics({**empty, "memory": "TOTAL PSS: 100"})
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "trial.csv"
            with (
                patch(
                    "sys.argv",
                    [
                        "survey_performance",
                        str(out),
                        "--build-type",
                        "debug",
                        "--samples",
                        "2",
                        "--interval",
                        "1",
                    ],
                ),
                patch.object(survey_performance, "collect", side_effect=[first, metrics(empty)]),
                patch.object(survey_performance.time, "sleep"),
            ):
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
