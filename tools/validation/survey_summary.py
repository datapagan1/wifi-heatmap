"""Summarize sanitized aggregate rows from survey_performance.csv."""

import argparse
import csv
import json
import math
from pathlib import Path


def numeric(row, field):
    try:
        value = float(row[field])
        return value if math.isfinite(value) else None
    except (KeyError, TypeError, ValueError):
        return None


def frame_deltas(rows):
    previous = None
    frames = janky = 0
    for row in rows:
        total = numeric(row, "ui_frames")
        slow = numeric(row, "ui_janky_frames")
        if total is None or slow is None or not total.is_integer() or not slow.is_integer():
            return None, None
        if not 0 <= slow <= total:
            return None, None
        if previous is not None:
            delta, late = total - previous[0], slow - previous[1]
            if not 0 <= late <= delta:
                return None, None
            frames += int(delta)
            janky += int(late)
        previous = total, slow
    return frames, janky


def summarize(rows):
    builds = {row.get("build_type") for row in rows}
    if len(builds) != 1 or not builds <= {"debug", "non-debuggable"}:
        raise ValueError("Expected one run with a known build type")
    modes = {row.get("collection_mode") for row in rows}
    if len(modes) != 1 or not modes <= {"survey", "memory"}:
        raise ValueError("Expected one collection mode")
    start = numeric(rows[0], "elapsed_s")
    end = 0
    for row in rows:
        elapsed = numeric(row, "elapsed_s")
        finish = numeric(row, "sample_end_s")
        if elapsed is None or finish is None or not end <= elapsed <= finish:
            raise ValueError("Missing or out-of-order sample times")
        end = finish

    def peak(field):
        values = (numeric(row, field) for row in rows)
        return max((v for v in values if v is not None and v >= 0), default=None)

    battery = [numeric(row, "battery_pct") for row in rows]
    unplugged = all((row.get("powered") or "").lower() == "false" for row in rows)
    drop = frames = janky = None
    if len(rows) >= 2 and end > start:
        frames, janky = frame_deltas(rows)
        if unplugged and all(v is not None and 0 <= v <= 100 for v in battery):
            drop = round(battery[0] - battery[-1], 2)
    return {
        "build_type": builds.pop(),
        "collection_mode": modes.pop(),
        "samples": len(rows),
        "duration_s": round(end - start, 2),
        "sampled_peak_pss_kib": peak("app_pss_kib"),
        "sampled_peak_rss_kib": peak("app_rss_kib"),
        "sampled_peak_java_heap_alloc_kib": peak("app_java_heap_alloc_kib"),
        "sampled_peak_native_heap_alloc_kib": peak("app_native_heap_alloc_kib"),
        "battery_drop_pct_points": drop,
        "thermal_peak": peak("thermal_status"),
        "max_sampled_hwui_p95_ms": peak("ui_p95_ms"),
        "hwui_frames_delta": frames,
        "hwui_janky_frames_delta": janky,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", type=Path)
    args = parser.parse_args()
    try:
        with args.csv.open(newline="", encoding="utf-8") as stream:
            result = summarize(list(csv.DictReader(stream, strict=True)))
    except (OSError, ValueError, csv.Error):
        parser.error("Expected a readable survey_performance CSV from one chronological run")
    print(json.dumps(result, sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
