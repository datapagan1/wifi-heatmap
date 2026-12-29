#!/usr/bin/env python3
"""Collect only aggregate, non-identifying Android survey performance metrics."""

import argparse
import csv
import math
import re
import subprocess
import time
from pathlib import Path

PACKAGE = "dev.datapagan.heatmap"
FIELDS = (
    "elapsed_s", "build_type", "battery_pct", "battery_temp_c", "charge_counter_uah",
    "powered", "thermal_status", "app_pss_kib", "ui_frames", "ui_janky_frames",
    "ui_p50_ms", "ui_p95_ms", "ui_p99_ms", "data_available_kib",
)


def number(text, pattern):
    match = re.search(pattern, text, re.MULTILINE)
    return int(match.group(1).replace(",", "")) if match else None


def battery(text):
    level = number(text, r"^\s*level:\s*(\d+)\s*$")
    scale = number(text, r"^\s*scale:\s*(\d+)\s*$")
    temp = number(text, r"^\s*temperature:\s*(-?\d+)\s*$")
    powered = re.findall(r"^\s*(?:AC|USB|Wireless|Dock) powered:\s*(true|false)\s*$",
                         text, re.MULTILINE | re.IGNORECASE)
    return {
        "battery_pct": round(level * 100 / scale, 2) if level is not None and scale else None,
        "battery_temp_c": temp / 10 if temp is not None else None,
        "charge_counter_uah": number(text, r"^\s*Charge counter:\s*(\d+)\s*$"),
        "powered": any(v.lower() == "true" for v in powered) if powered else None,
    }


def metrics(outputs):
    gfx = outputs["gfx"]
    disk = outputs["disk"]
    # df -k /data reports the actual mounted filesystem, which may be a bind mount.
    disk_rows = re.findall(
        r"^[^\s]+[ \t]+\d+[ \t]+\d+[ \t]+(\d+)[ \t]+\d+%[ \t]+(/data(?:/[^\s]+)?)[ \t]*$",
        disk, re.MULTILINE,
    )
    exact = [int(available) for available, mount in disk_rows if mount == "/data"]
    available = exact[0] if len(exact) == 1 else (
        int(disk_rows[0][0]) if len(disk_rows) == 1 else None
    )
    memory = outputs["memory"]
    pss = number(memory, r"^[ \t]*TOTAL PSS:[ \t]*([\d,]+)")
    if pss is None:
        # AOSP Android 10's App Summary prints TOTAL next to TOTAL SWAP (PSS or KB).
        pss = number(memory, r"^[ \t]*TOTAL:[ \t]*([\d,]+)[ \t]+TOTAL SWAP (?:PSS|\(KB\)):")
    return {
        **battery(outputs["battery"]),
        "thermal_status": number(outputs["thermal"], r"^\s*Thermal Status:\s*(\d+)\s*$"),
        "app_pss_kib": pss,
        "ui_frames": number(gfx, r"^\s*Total frames rendered:\s*([\d,]+)"),
        "ui_janky_frames": number(gfx, r"^\s*Janky frames:\s*([\d,]+)"),
        **{f"ui_p{p}_ms": number(gfx, rf"^\s*{p}th percentile:\s*(\d+)ms")
           for p in (50, 95, 99)},
        "data_available_kib": available,
    }


def adb(*args):
    # Input commands are fixed. Never print dumpsys, adb errors, or device IDs.
    try:
        result = subprocess.run(["adb", "shell", *args], capture_output=True,
                                text=True, timeout=15, check=False)
        return result.stdout if result.returncode == 0 else ""
    except (OSError, subprocess.TimeoutExpired):
        return ""


def collect():
    return metrics({
        "battery": adb("dumpsys", "battery"),
        "thermal": adb("dumpsys", "thermalservice"),
        "memory": adb("dumpsys", "meminfo", PACKAGE),
        "gfx": adb("dumpsys", "gfxinfo", PACKAGE),
        "disk": adb("df", "-k", "/data"),
    })


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="new CSV file; never overwritten")
    parser.add_argument("--build-type", choices=("debug", "non-debuggable"), required=True,
                        help="actual installed build; timing budgets apply only to non-debuggable builds")
    parser.add_argument("--samples", type=int, default=31)
    parser.add_argument("--interval", type=float, default=60, help="seconds between samples")
    args = parser.parse_args()
    if args.samples < 1 or not math.isfinite(args.interval) or args.interval < 1:
        parser.error("samples and interval must be positive (at least one second)")
    start = time.monotonic()
    with args.output.open("x", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, FIELDS, lineterminator="\n")
        writer.writeheader()
        for index in range(args.samples):
            if index:
                time.sleep(max(0, start + index * args.interval - time.monotonic()))
            elapsed = round(time.monotonic() - start, 2)
            result = collect()
            if all(value is None for value in result.values()):
                raise SystemExit(f"No metrics available: check adb connection and device authorization. "
                                 f"Previously collected {index} rows are kept in the CSV.")
            writer.writerow({"elapsed_s": elapsed, "build_type": args.build_type, **result})
            stream.flush()
    print(f"Recorded {args.samples} aggregate samples; blank fields are unavailable.")


if __name__ == "__main__":
    main()
