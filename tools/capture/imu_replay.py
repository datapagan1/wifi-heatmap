"""Private, immutable Android IMU replay index; no camera/IMU calibration implied."""

import argparse
from contextlib import contextmanager
import heapq
import json
from pathlib import Path

from tools.capture.reader import MAX_AUX_RECORD_BYTES, read_capture, read_json, validate_aux
from tools.capture.source import digest, signature


SOURCES = {
    "accelerometer": ("m/s^2", 3),
    "accelerometer_uncalibrated": ("m/s^2", 6),
    "gyroscope": ("rad/s", 3),
    "gyroscope_uncalibrated": ("rad/s", 6),
}


def checked_sources(accel, gyro):
    if accel not in ("accelerometer", "accelerometer_uncalibrated") or gyro not in (
        "gyroscope",
        "gyroscope_uncalibrated",
    ):
        raise ValueError("Explicitly select one accelerometer and one gyroscope source")
    return accel, gyro


def motion_rows(directory, source, count, start, max_gap_ns, report):
    """Stream only the validated prefix, in native file order; offsets refer to original bytes."""
    last = None
    epoch = 0
    broken = False
    with (directory / (source + ".jsonl")).open("rb") as stream:
        for i in range(count):
            offset = stream.tell()
            raw = stream.readline(MAX_AUX_RECORD_BYTES + 1)
            if not raw.endswith(b"\n") or len(raw) > MAX_AUX_RECORD_BYTES:
                raise ValueError("IMU source changed or invalid accepted prefix")
            row = json.loads(raw)
            if row["id"] != i:
                raise ValueError("IMU source record ID changed")
            validate_aux(row, source)
            native, arrival = row["sensor_ns"], row["elapsed_ns"]
            # Android documents SensorEvent.timestamp in elapsedRealtimeNanos time.
            # Do not silently correct a vendor timestamp that contradicts acquisition.
            if native < start or native > arrival:
                report["excluded_clock"] += 1
                broken = True
                continue
            if last is not None and native <= last:
                report["excluded_nonfresh"] += 1
                broken = True
                continue
            if last is not None and native - last > max_gap_ns:
                report["gaps"] += 1
                broken = True
            if broken and last is not None:
                epoch += 1
            if report["first_sensor_ns"] is None:
                report["first_sensor_ns"] = native
            report["last_sensor_ns"] = native
            report["selected"] += 1
            report["max_arrival_delay_ns"] = max(report["max_arrival_delay_ns"], arrival - native)
            yield dict(
                type="sample",
                source=source,
                id=i,
                sensor_ns=native,
                elapsed_ns=arrival,
                offset=offset,
                bytes=len(raw),
                epoch=epoch,
                break_before=last is None or broken,
            )
            last = native
            broken = False


def source_hashes(directory, sources):
    names = ["manifest.json", *(s + ".jsonl" for s in sources)]
    if (directory / "complete.json").exists():
        names.append("complete.json")
    return {name: digest(directory / name) for name in sorted(names)}


@contextmanager
def imu_replay(directory, accel, gyro, max_gap_ns=100_000_000):
    """Merge two validated native-clock streams without interpolation or pose association."""
    sources = checked_sources(accel, gyro)
    if type(max_gap_ns) is not int or max_gap_ns <= 0:
        raise ValueError("Require a positive IMU continuity gap in ns")
    directory = Path(directory)
    before = signature(directory)
    summary = read_capture(directory)
    start = read_json(directory / "manifest.json")["start_elapsed_ns"]
    by_source = {}
    for source in sources:
        available = summary["stream_status"][source]
        if available["state"] != "ENABLED" or not available["count"]:
            raise ValueError(f"Selected {source} has no recorded samples; no fallback")
        by_source[source] = dict(
            available=available["count"],
            selected=0,
            gaps=0,
            excluded_nonfresh=0,
            excluded_clock=0,
            first_sensor_ns=None,
            last_sensor_ns=None,
            max_arrival_delay_ns=0,
        )
    hashes = source_hashes(directory, sources)
    if signature(directory) != before:
        raise ValueError("Recording changed during IMU validation")
    report = dict(
        capture_complete=summary["complete"],
        max_gap_ns=max_gap_ns,
        by_source=by_source,
        source_files=hashes,
        overlap_ns=None,
    )
    iterators = [
        motion_rows(directory, s, by_source[s]["available"], start, max_gap_ns, by_source[s])
        for s in sources
    ]
    try:
        # Native clock only: deterministic tie order, no resampling or claimed synchronous pair.
        yield heapq.merge(*iterators, key=lambda row: (row["sensor_ns"], row["source"])), report
        if any(
            r["selected"] + r["excluded_clock"] + r["excluded_nonfresh"] != r["available"]
            for r in by_source.values()
        ):
            raise ValueError("Consume the complete IMU replay before using its report")
        if not all(r["selected"] for r in by_source.values()):
            raise ValueError("No accepted samples in selected IMU pair")
        lo = max(r["first_sensor_ns"] for r in by_source.values())
        hi = min(r["last_sensor_ns"] for r in by_source.values())
        if hi > lo:
            report["overlap_ns"] = [lo, hi]
        if signature(directory) != before or source_hashes(directory, sources) != hashes:
            raise ValueError("Recording changed during IMU replay")
    finally:
        for iterator in iterators:
            iterator.close()


def write_index(directory, output, accel, gyro, max_gap_ns=100_000_000):
    directory, output = Path(directory), Path(output)
    if output.resolve().is_relative_to(directory.resolve()):
        raise ValueError("Output must be outside recording")
    if output.exists():
        raise FileExistsError(output)
    created = False
    try:
        # Keep the file open through context exit so verified completion can be emitted.
        with output.open("x", encoding="utf-8") as index:
            created = True

            def emit(row):
                index.write(json.dumps(row, allow_nan=False, separators=(",", ":")) + "\n")

            with imu_replay(directory, accel, gyro, max_gap_ns) as (samples, report):
                emit(
                    dict(
                        type="header",
                        schema_version=1,
                        timebase="android_sensor_elapsed_realtime_ns",
                        axes="android_device_default_orientation",
                        pose_association="none",
                        extrinsics="unverified",
                        source_files=report["source_files"],
                        sources={
                            s: dict(units=SOURCES[s][0], native_components=SOURCES[s][1])
                            for s in checked_sources(accel, gyro)
                        },
                        capture_complete=report["capture_complete"],
                        max_gap_ns=max_gap_ns,
                    )
                )
                for sample in samples:
                    emit(sample)
            emit(
                dict(type="summary", by_source=report["by_source"], overlap_ns=report["overlap_ns"])
            )
    except BaseException:
        if created:
            output.unlink(missing_ok=True)
        raise
    # Return only counts, never absolute timestamps or values, in routine terminal output.
    return dict(
        capture_complete=report["capture_complete"],
        by_source={
            s: {k: v for k, v in r.items() if not k.endswith("_ns")}
            for s, r in report["by_source"].items()
        },
        overlap_available=report["overlap_ns"] is not None,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument(
        "--accel", choices=("accelerometer", "accelerometer_uncalibrated"), required=True
    )
    parser.add_argument("--gyro", choices=("gyroscope", "gyroscope_uncalibrated"), required=True)
    parser.add_argument("--max-gap-ns", type=int, default=100_000_000)
    args = parser.parse_args()
    print(
        json.dumps(
            write_index(args.directory, args.output, args.accel, args.gyro, args.max_gap_ns),
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
