#!/usr/bin/env python3
"""Refresh the documented Depth device snapshot from saved English Google HTML."""

import argparse
import csv
import hashlib
import json
from datetime import date
from html.parser import HTMLParser
from pathlib import Path

SOURCE = "https://developers.google.com/ar/devices?hl=en"
REGIONS = {"google_play": "Google Play", "android_china": "China"}
HEADER = ("Manufacturer", "Device model", "Comments")
DEPTH = "Supports Depth API"
NO_DEPTH = "Does not support Depth API"
TOF = "Supports time-of-flight (ToF) hardware depth sensor"
AMBIGUOUS = {"Supports Depth AP", "Suppoers Depth API"}
FIELDS = ("region", "manufacturer", "model", "depth_flag", "other_source_comments")
LICENSE = "https://creativecommons.org/licenses/by/4.0/"
DEFAULT_OUTPUT = Path(__file__).resolve().parents[2] / "docs/user-guide/depth-data"


class DeviceTables(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.region = None
        self.tables = {}
        self.table = None
        self.row = None
        self.cell = None

    def handle_starttag(self, tag, attrs):
        if tag in {"h1", "h2"}:
            self.region = REGIONS.get(dict(attrs).get("id"))
        elif tag == "table" and self.region:
            if self.table is not None or self.region in self.tables:
                raise ValueError(f"Unexpected table in {self.region}")
            self.table = []
        elif tag == "tr" and self.table is not None:
            self.row = []
        elif tag in {"td", "th"} and self.row is not None:
            self.cell = [""]
        elif tag == "br" and self.cell is not None:
            self.cell.append("")

    def handle_data(self, data):
        if self.cell is not None:
            self.cell[-1] += data

    def handle_endtag(self, tag):
        if tag in {"td", "th"} and self.cell is not None:
            self.row.append(tuple(" ".join(line.split()) for line in self.cell))
            self.cell = None
        elif tag == "tr" and self.row is not None:
            self.table.append(self.row)
            self.row = None
        elif tag == "table" and self.table is not None:
            self.tables[self.region] = self.table
            self.table = None


def extract(html):
    parser = DeviceTables()
    parser.feed(html)
    parser.close()
    if set(parser.tables) != set(REGIONS.values()) or parser.table is not None:
        raise ValueError("Missing or incomplete regional device tables")

    confirmed, ambiguous, counts = [], [], {}
    for region in REGIONS.values():
        header, *rows = parser.tables[region]
        if header != [(name,) for name in HEADER] or not rows:
            raise ValueError(f"Unexpected table header or empty table: {region}")
        counts[region] = {"listed": len(rows), "confirmed": 0, "ambiguous": 0}
        for row in rows:
            if len(row) != 3 or len(row[0]) != 1 or len(row[1]) != 1:
                raise ValueError(f"Unexpected row structure: {region}: {row}")
            manufacturer, model = row[0][0], row[1][0]
            if not manufacturer or not model:
                raise ValueError(f"Missing manufacturer or model: {region}: {row}")
            comments = [part for part in row[2] if part]
            # A changed or combined flag requires manual review, even if a separate
            # positive flag is present. ToF hardware alone is not a Depth API flag.
            flags = [part for part in comments if part in {DEPTH, NO_DEPTH} or part in AMBIGUOUS]
            if any(
                "depth" in part.lower() and part not in flags and part != TOF for part in comments
            ):
                raise ValueError(f"Unrecognized depth flag: {region}: {row}")
            if len(flags) > 1:
                raise ValueError(f"Conflicting depth flags: {region}: {row}")
            if not flags or flags[0] == NO_DEPTH:
                continue
            flag = flags[0]
            record = (
                region,
                manufacturer,
                model,
                flag,
                " | ".join(part for part in comments if part != flag),
            )
            kind = "confirmed" if flag == DEPTH else "ambiguous"
            (confirmed if kind == "confirmed" else ambiguous).append(record)
            counts[region][kind] += 1
    return confirmed, ambiguous, counts


def check_counts(old, new):
    # Guard accidental partial downloads or source structure changes. Deliberate
    # large changes require checking the upstream table and reviewing the diff.
    for region in REGIONS.values():
        for key in ("listed", "confirmed"):
            previous = old[region][key]
            current = new[region][key]
            if abs(current - previous) > max(5, previous * 0.1):
                raise ValueError(f"{region} {key}: {previous} -> {current}; inspect source")
        if new[region]["ambiguous"] != old[region]["ambiguous"]:
            raise ValueError(f"{region}: ambiguous flag count changed; inspect source")


def write_csv(path, rows):
    with path.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow(FIELDS)
        writer.writerows(rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("html", type=Path, help="saved English HTML from the official source")
    parser.add_argument("--date", required=True, type=date.fromisoformat, help="retrieval date")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    parser.add_argument(
        "--accept-count-change",
        action="store_true",
        help="only after inspecting the source and reviewing a large/ambiguous count change",
    )
    args = parser.parse_args()
    raw = args.html.read_bytes()
    confirmed, ambiguous, counts = extract(raw.decode("utf-8"))
    metadata = args.output / "snapshot.json"
    if metadata.exists() and not args.accept_count_change:
        check_counts(json.loads(metadata.read_text())["counts"], counts)
    elif not metadata.exists() and not args.accept_count_change:
        # A first snapshot also needs an explicit human-inspected baseline.
        raise ValueError("No previous snapshot; inspect counts and use --accept-count-change")
    args.output.mkdir(parents=True, exist_ok=True)
    write_csv(args.output / "confirmed.csv", confirmed)
    write_csv(args.output / "ambiguous.csv", ambiguous)
    metadata.write_text(
        json.dumps(
            {
                "source": SOURCE,
                "retrieved_on": args.date.isoformat(),
                "source_sha256": hashlib.sha256(raw).hexdigest(),
                "attribution": "Google, ARCore supported devices. Adapted into filtered regional CSV rows.",
                "license": LICENSE,
                "counts": counts,
            },
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )
    print(json.dumps(counts, indent=2))


if __name__ == "__main__":
    main()
