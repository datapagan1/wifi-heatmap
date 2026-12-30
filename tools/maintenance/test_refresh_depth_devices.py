import csv
import json
import unittest
from pathlib import Path

from .refresh_depth_devices import DEPTH, FIELDS, check_counts, extract


def table(region, rows, header="Device model"):
    return f'<h2 id="{region}">Region</h2><table><tr><th>Manufacturer</th><th>{header}</th><th>Comments</th></tr>{rows}</table>'


def row(model, comments):
    return f"<tr><td>Example</td><td>{model}</td><td>{comments}</td></tr>"


class TestDepthSnapshot(unittest.TestCase):
    def fixture(self):
        return table(
            "google_play",
            (
                row("Exact +", "Supports Depth API<br>Does not support Geospatial API")
                + row("No depth", "Does not support Depth API")
                + row("Unknown", "")
                + row("Typo", "Supports Depth AP")
            ),
        ) + table(
            "android_china",
            row("Family &amp; variant", "Supports Depth API<br>Requires Android 13"),
        )

    def test_exact_flags_and_regional_rows(self):
        confirmed, ambiguous, counts = extract(self.fixture())
        self.assertEqual(
            confirmed,
            [
                ("Google Play", "Example", "Exact +", DEPTH, "Does not support Geospatial API"),
                ("China", "Example", "Family & variant", DEPTH, "Requires Android 13"),
            ],
        )
        self.assertEqual(ambiguous, [("Google Play", "Example", "Typo", "Supports Depth AP", "")])
        self.assertEqual(counts["Google Play"], {"listed": 4, "confirmed": 1, "ambiguous": 1})

    def test_missing_region_changed_header_and_unknown_flag_stop(self):
        for changed in (
            self.fixture().replace('id="android_china"', 'id="other"'),
            self.fixture().replace("Device model", "Model name"),
            self.fixture().replace("Supports Depth AP</td>", "Suppports Depth API</td>"),
        ):
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                extract(changed)

    def test_combined_or_conflicting_flags_require_review(self):
        for changed in (
            self.fixture().replace(
                "Supports Depth API<br>Does not support Geospatial API",
                "Supports Depth API, not Geospatial API",
            ),
            self.fixture().replace(
                "Supports Depth API<br>Does not support Geospatial API",
                "Supports Depth API<br>Does not support Depth API",
            ),
            self.fixture().replace(
                "Supports Depth API<br>Does not support Geospatial API",
                "Supports Depth API<br>Depth API not available on some variants",
            ),
        ):
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                extract(changed)

    def test_tof_note_does_not_confirm_depth_api(self):
        tof = "Supports time-of-flight (ToF) hardware depth sensor"
        html = table("google_play", row("Sensor only", tof)) + table(
            "android_china", row("Confirmed sensor", DEPTH + "<br>" + tof)
        )
        confirmed, ambiguous, _ = extract(html)
        self.assertEqual(confirmed, [("China", "Example", "Confirmed sensor", DEPTH, tof)])
        self.assertEqual(ambiguous, [])

    def test_guard_counts(self):
        baseline = {
            region: {"listed": 100, "confirmed": 80, "ambiguous": 1}
            for region in ("Google Play", "China")
        }
        changed = json.loads(json.dumps(baseline))
        changed["China"]["listed"] = 109
        check_counts(baseline, changed)
        changed["China"]["listed"] = 70
        with self.assertRaises(ValueError):
            check_counts(baseline, changed)
        changed = json.loads(json.dumps(baseline))
        changed["China"]["ambiguous"] = 0
        with self.assertRaises(ValueError):
            check_counts(baseline, changed)

    def test_committed_snapshot_matches_metadata(self):
        data = Path(__file__).resolve().parents[2] / "docs/user-guide/depth-data"
        metadata = json.loads((data / "snapshot.json").read_text())
        for kind in ("confirmed", "ambiguous"):
            with (data / f"{kind}.csv").open(newline="", encoding="utf-8") as stream:
                reader = csv.DictReader(stream)
                self.assertEqual(tuple(reader.fieldnames), FIELDS)
                rows = list(reader)
            for region, counts in metadata["counts"].items():
                self.assertEqual(sum(r["region"] == region for r in rows), counts[kind])
            self.assertTrue(all((r["depth_flag"] == DEPTH) == (kind == "confirmed") for r in rows))
            self.assertTrue(
                all(
                    not value.startswith(("=", "+", "-", "@")) for r in rows for value in r.values()
                )
            )
            if kind == "confirmed":
                self.assertTrue(
                    any(
                        r["manufacturer"] == "Samsung" and r["model"] == "Galaxy S24+" for r in rows
                    )
                )
