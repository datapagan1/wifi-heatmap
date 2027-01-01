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
    "elapsed_s",
    "build_type",
    "battery_pct",
    "battery_temp_c",
    "charge_counter_uah",
    "powered",
    "thermal_status",
    "app_pss_kib",
    "ui_frames",
    "ui_janky_frames",
    "ui_p50_ms",
    "ui_p95_ms",
    "ui_p99_ms",
    "data_available_kib",
    "app_rss_kib",
    "app_java_resident_kib",
    "app_native_resident_kib",
    "app_java_heap_alloc_kib",
    "app_native_heap_alloc_kib",
    "sample_end_s",
    "collection_mode",
)


def number(text, pattern):
    match = re.search(pattern, text, re.MULTILINE)
    if match is None:
        return None
    try:
        return int(match.group(1).replace(",", ""))
    except ValueError:
        return None


def battery(text):
    if "UPDATES STOPPED" in text.upper():
        text = ""  # Android is reporting simulated battery state.
    level = number(text, r"^\s*level:\s*(\d+)\s*$")
    scale = number(text, r"^\s*scale:\s*(\d+)\s*$")
    temp = number(text, r"^\s*temperature:\s*(-?\d+)\s*$")
    sources = re.findall(r"^\s*(\w+) powered:(.*)$", text.lower(), re.MULTILINE)
    states = {value.strip() for _, value in sources}
    powered = None
    if "true" in states:
        powered = True
    elif states == {"false"} and {"ac", "usb", "wireless"} <= {name for name, _ in sources}:
        powered = False  # Older Android versions omit Dock.
    return {
        "battery_pct": round(level * 100 / scale, 2) if level is not None and scale else None,
        "battery_temp_c": temp / 10 if temp is not None else None,
        "charge_counter_uah": number(text, r"^\s*Charge counter:\s*(\d+)\s*$"),
        "powered": powered,
    }


def process_memory(text):
    """Use only the app's main process if dumpsys returns multiple sections.

    Raw process IDs and names are never emitted. A summary resident value is not a
    heap allocator count; Heap Alloc is read only from a recognized detailed table.
    """
    headers = list(
        re.finditer(r"^\s*\*\* MEMINFO in pid \d+ \[([^\]]+)\] \*\*[^\n]*$", text, re.MULTILINE)
    )
    if headers:
        targets = [i for i, header in enumerate(headers) if header.group(1) == PACKAGE]
        if len(targets) != 1:
            text = ""
        else:
            i = targets[0]
            text = text[
                headers[i].end() : headers[i + 1].start() if i + 1 < len(headers) else len(text)
            ]
    pss = number(text, r"^[ \t]*TOTAL PSS:[ \t]*([\d,]+)")
    if pss is None:
        # AOSP API 29's App Summary prints TOTAL next to TOTAL SWAP (PSS or KB).
        pss = number(text, r"^[ \t]*TOTAL:[ \t]*([\d,]+)[ \t]+TOTAL SWAP (?:PSS|\(KB\)):")
    # The detailed table ends with three allocator columns across supported AOSP
    # layouts; refuse unknown columns rather than guess which number is allocated.
    allocator_header = re.search(r"^.*\bSize[ \t]+Alloc[ \t]+Free[ \t]*$", text, re.MULTILINE)

    def allocated(label):
        if allocator_header is None:
            return None
        match = re.search(
            r"^[ \t]*" + label + r"[ \t]+([^\n]+)$", text[allocator_header.end() :], re.MULTILINE
        )
        if not match:
            return None
        values = match.group(1).split()
        if len(values) not in (7, 8, 9) or not all(
            re.fullmatch(r"\d+(?:,\d{3})*", v) for v in values[-3:]
        ):
            return None
        return int(values[-2].replace(",", ""))

    return {
        "app_pss_kib": pss,
        "app_rss_kib": number(text, r"\bTOTAL RSS:[ \t]*([\d,]+)"),
        "app_java_resident_kib": number(text, r"^[ \t]*Java Heap:[ \t]*([\d,]+)"),
        "app_native_resident_kib": number(text, r"^[ \t]*Native Heap:[ \t]*([\d,]+)"),
        "app_java_heap_alloc_kib": allocated("Dalvik Heap"),
        "app_native_heap_alloc_kib": allocated("Native Heap"),
    }


def metrics(outputs):
    gfx = outputs["gfx"]
    disk = outputs["disk"]
    # df -k /data reports the actual mounted filesystem, which may be a bind mount.
    disk_rows = re.findall(
        r"^[^\s]+[ \t]+\d+[ \t]+\d+[ \t]+(\d+)[ \t]+\d+%[ \t]+(/data(?:/[^\s]+)?)[ \t]*$",
        disk,
        re.MULTILINE,
    )
    exact = [int(available) for available, mount in disk_rows if mount == "/data"]
    available = (
        exact[0] if len(exact) == 1 else (int(disk_rows[0][0]) if len(disk_rows) == 1 else None)
    )
    return {
        **battery(outputs["battery"]),
        "thermal_status": number(outputs["thermal"], r"^\s*Thermal Status:\s*(\d+)\s*$"),
        **process_memory(outputs["memory"]),
        "ui_frames": number(gfx, r"^\s*Total frames rendered:\s*([\d,]+)"),
        "ui_janky_frames": number(gfx, r"^\s*Janky frames:\s*([\d,]+)"),
        **{f"ui_p{p}_ms": number(gfx, rf"^\s*{p}th percentile:\s*(\d+)ms") for p in (50, 95, 99)},
        "data_available_kib": available,
    }


def adb(*args):
    # Input commands are fixed. Never print dumpsys, adb errors, or device IDs.
    try:
        result = subprocess.run(
            ["adb", "shell", *args], capture_output=True, text=True, timeout=15, check=False
        )
        return result.stdout if result.returncode == 0 else ""
    except (OSError, subprocess.TimeoutExpired):
        return ""


def collect(memory_only=False):
    memory = adb("dumpsys", "meminfo", PACKAGE)
    if memory_only:
        # Keep the query short; battery, thermal, disk and HWUI belong to a separate run.
        return metrics(dict(battery="", thermal="", memory=memory, gfx="", disk=""))
    return metrics(
        {
            "battery": adb("dumpsys", "battery"),
            "thermal": adb("dumpsys", "thermalservice"),
            "memory": memory,
            "gfx": adb("dumpsys", "gfxinfo", PACKAGE),
            "disk": adb("df", "-k", "/data"),
        }
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="new CSV file; never overwritten")
    parser.add_argument(
        "--build-type",
        choices=("debug", "non-debuggable"),
        required=True,
        help="actual installed build; timing budgets apply only to non-debuggable builds",
    )
    parser.add_argument("--samples", type=int, default=31)
    parser.add_argument("--interval", type=float, default=60, help="seconds between samples")
    parser.add_argument(
        "--memory-only", action="store_true", help="sample only app memory; permits 0.25 s interval"
    )
    args = parser.parse_args()
    minimum = 0.25 if args.memory_only else 1
    if args.samples < 1 or not math.isfinite(args.interval) or args.interval < minimum:
        parser.error(f"samples must be positive and interval at least {minimum} seconds")
    start = time.monotonic()
    with args.output.open("x", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, FIELDS, lineterminator="\n")
        writer.writeheader()
        for index in range(args.samples):
            if index:
                time.sleep(max(0, start + index * args.interval - time.monotonic()))
            elapsed = round(time.monotonic() - start, 2)
            result = collect(args.memory_only)
            end = round(time.monotonic() - start, 2)
            if all(value is None for value in result.values()):
                raise SystemExit(
                    f"No metrics available: check adb connection and device authorization. "
                    f"Previously collected {index} rows are kept in the CSV."
                )
            writer.writerow(
                {
                    "elapsed_s": elapsed,
                    "sample_end_s": end,
                    "collection_mode": "memory" if args.memory_only else "survey",
                    "build_type": args.build_type,
                    **result,
                }
            )
            stream.flush()
    print(f"Recorded {args.samples} aggregate samples; blank fields are unavailable.")


if __name__ == "__main__":
    main()
