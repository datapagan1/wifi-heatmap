"""Evaluate locally recorded stationary waypoints against an exported Walk & Scan CSV."""

import argparse
import csv
import json
import math
import statistics
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class Stop:
    reference: complex
    start_ms: int
    end_ms: int


def point(row):
    x, y = float(row["x_m"]), float(row["y_m"])
    if not (math.isfinite(x) and math.isfinite(y)):
        raise ValueError("Coordinates must be finite metres")
    return complex(x, y)


def load_samples(path):
    with path.open(newline="", encoding="utf-8-sig") as file:
        rows = csv.DictReader(file)
        return [
            (int(row["time_ms"]), point(row))
            for row in rows
            if row["automatic"].lower() == "true"
        ]


def load_stops(path):
    with path.open(newline="", encoding="utf-8-sig") as file:
        return [
            Stop(point(row), int(row["start_ms"]), int(row["end_ms"]))
            for row in csv.DictReader(file)
        ]


def evaluate(samples, stops, imported=False):
    """The first two stops align standalone walks; all other stops are held out."""
    if len(stops) < 4:
        raise ValueError("Use at least four stops: two anchors, a held-out point, and return")
    if stops[0].reference != stops[-1].reference:
        raise ValueError("The final reference waypoint must repeat the start")
    if any(stop.start_ms > stop.end_ms for stop in stops) or any(
        a.end_ms >= b.start_ms for a, b in zip(stops, stops[1:])
    ):
        raise ValueError("Stop windows must be ordered and non-overlapping")
    groups = [
        [p for time, p in samples if stop.start_ms <= time <= stop.end_ms]
        for stop in stops
    ]
    # Use coordinate-wise medians while the phone is held still. Three samples minimum.
    observed = [
        complex(statistics.median(p.real for p in group),
                statistics.median(p.imag for p in group))
        if len(group) >= 3 else None
        for group in groups
    ]
    missing = [i + 1 for i, p in enumerate(observed) if p is None]
    report = {
        "mode": "imported" if imported else "standalone",
        "sample_counts": [len(group) for group in groups],
        "insufficient_stops": missing,
        "evaluated_stops": 0,
        "expected_stops": len(stops) if imported else len(stops) - 2,
        "median_error_m": None,
        "worst_error_m": None,
        "loop_drift_m": None,
        "anchor_distance_error_m": None,
        "complete": not missing,
    }
    if observed[0] is not None and observed[-1] is not None:
        report["loop_drift_m"] = abs(observed[-1] - observed[0])

    if imported:
        register = lambda p: p
        start = 0
    else:
        start = 2
        if observed[0] is None or observed[1] is None:
            return report
        measured = observed[1] - observed[0]
        reference = stops[1].reference - stops[0].reference
        if abs(measured) < .75 or abs(reference) < .75:
            raise ValueError("Standalone anchor separation must be at least 0.75 m")
        report["anchor_distance_error_m"] = abs(abs(measured) - abs(reference))
        # Unit rotation and translation only. Never fit scale or use held-out samples.
        rotation = (reference / abs(reference)) / (measured / abs(measured))
        register = lambda p: stops[0].reference + rotation * (p - observed[0])

    errors = [
        abs(register(p) - stop.reference)
        for p, stop in zip(observed[start:], stops[start:])
        if p is not None
    ]
    report["evaluated_stops"] = len(errors)
    if errors:
        report["median_error_m"] = statistics.median(errors)
        report["worst_error_m"] = max(errors)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("export", type=Path, help="Walk & Scan CSV export")
    parser.add_argument("waypoints", type=Path, help="Measured reference and capture windows CSV")
    parser.add_argument("--imported", action="store_true", help="Already aligned to calibrated plan")
    args = parser.parse_args()
    try:
        report = evaluate(load_samples(args.export), load_stops(args.waypoints), args.imported)
    except (OSError, ValueError, KeyError) as error:
        parser.error(str(error))
    print(json.dumps(report, indent=2, allow_nan=False))
    return 0 if report["complete"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
