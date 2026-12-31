"""Write/read compact raw-observation packages without materializing cell rows."""

import argparse
import hashlib
import json
import math
import re
import struct
from collections import Counter
from pathlib import Path

from tools.capture.depth_replay import depth_replay
from tools.reconstruction.artifact import source_identity
from tools.reconstruction.coverage import Coverage, collect_recording

HEADER = "coverage.json"
ROWS = "cells.csv"
FORMAT = "raw_coverage_rows"
MAX_METADATA = 1024 * 1024  # Metadata only; streaming payload remains uncapped.
MAX_LONG = 2**63 - 1
ROW = re.compile(rb"(0|[1-9][0-9]{0,18}),(0|[1-9][0-9]{0,18}),(0|[1-9][0-9]{0,18})\n")
SHA = re.compile(r"[0-9a-f]{64}")
STATES = ("surface", "free", "conflicting", "unknown")


def tally(counts, capacity):
    return {**{k: counts[k] for k in STATES[:-1]}, "unknown": capacity - sum(counts.values())}


def write_package(source, output, **settings):
    """Create a separate local package; write the header last, never overwrite."""
    source, output = Path(source), Path(output)
    if output.resolve().is_relative_to(source.resolve()) or output.exists() or output.is_symlink():
        raise ValueError("Choose a new directory outside the recording")
    coverage, provenance = collect_recording(source, **settings)
    output.mkdir()
    try:
        sha = hashlib.sha256()
        size = populated = 0
        with (output / ROWS).open("xb") as stream:
            nx, ny, nz = coverage.shape
            for index in range(nx * ny * nz):
                x, remainder = divmod(index, ny * nz)
                y, z = divmod(remainder, nz)
                cell = (x, y, z)
                surface, free = coverage.surface[cell], coverage.free[cell]
                if not surface and not free:
                    continue
                row = f"{index},{surface},{free}\n".encode("ascii")
                stream.write(row)
                sha.update(row)
                size += len(row)
                populated += 1
        data = {
            **coverage.metadata(),
            **provenance,
            "schema_version": 2,
            "format": FORMAT,
            "rows": dict(path=ROWS, bytes=size, sha256=sha.hexdigest(), count=populated),
        }
        encoded = (
            json.dumps(data, allow_nan=False, separators=(",", ":"), sort_keys=True) + "\n"
        ).encode()
        if len(encoded) > MAX_METADATA:
            raise ValueError("Coverage metadata too large")
        with (output / HEADER).open("xb") as stream:
            stream.write(encoded)
        return data
    except BaseException:
        for name in (HEADER, ROWS):
            (output / name).unlink(missing_ok=True)
        output.rmdir()
        raise


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Duplicate metadata field")
        result[key] = value
    return result


def nonnegative_long(value):
    return type(value) is int and 0 <= value <= MAX_LONG


def same_json(actual, declared):
    """Match nested JSON types as well as values (True is not the integer 1)."""
    return json.dumps(actual, sort_keys=True, allow_nan=False) == json.dumps(
        declared, sort_keys=True, allow_nan=False
    )


def check_header(header, source):
    if (
        type(header.get("schema_version")) is not int
        or header["schema_version"] != 2
        or header.get("format") != FORMAT
        or header.get("coordinates") != "observed_anchor_relative_metres"
        or header.get("source_kind") != "RAW"
        or header.get("count_basis") != "pictures"
    ):
        raise ValueError("Unknown observation format or basis")
    spacing = header["spacing_xyz_m"]
    if (
        len(spacing) != 3
        or spacing[0] != spacing[2]
        or any(
            type(v) not in (int, float)
            for v in (*spacing, *header["origin_xyz_m"], header["endpoint_axial_margin_m"])
        )
    ):
        raise ValueError("Invalid metric spacing")
    grid = Coverage(
        header["origin_xyz_m"],
        header["shape_xyz"],
        spacing[0],
        spacing[1],
        header["min_raw_confidence"],
        header["endpoint_axial_margin_m"],
    )
    pictures = header["pictures"]
    if set(header) != set(grid.metadata()) | {
        "source",
        "depth_replay",
        "selected_ids_sha256_le_u64",
        "format",
        "rows",
    }:
        raise ValueError("Unexpected coverage metadata fields")
    if (
        not all(
            nonnegative_long(header[key]) for key in ("pictures", "valid_pixels", "invalid_pixels")
        )
        or not pictures
    ):
        raise ValueError("Invalid picture or pixel counts")
    identity = header["source"]
    if not same_json(source_identity(source, identity["segment"], ["raw_depth"]), identity):
        raise ValueError("Source fingerprint mismatch")
    if not SHA.fullmatch(header["selected_ids_sha256_le_u64"]):
        raise ValueError("Invalid RAW selection hash")
    # Verify the selected frame identities and counts, not the producer's
    # individual evidence classifications. No native payload reconstructed.
    sha = hashlib.sha256()
    pixels = 0
    with depth_replay(source, identity["segment"], ("RAW",)) as (frames, report):
        for frame in frames:
            sha.update(struct.pack("<Q", frame["id"]))
            pixels += frame["width"] * frame["height"]
    if (
        not same_json(report, header["depth_replay"])
        or report["by_kind"]["RAW"]["selected"] != pictures
        or sha.hexdigest() != header["selected_ids_sha256_le_u64"]
        or pixels != header["valid_pixels"] + header["invalid_pixels"]
    ):
        raise ValueError("RAW selection provenance mismatch")
    rows = header["rows"]
    if (
        set(rows) != {"path", "bytes", "sha256", "count"}
        or rows["path"] != ROWS
        or not all(nonnegative_long(rows[key]) for key in ("bytes", "count"))
        or rows["count"] > math.prod(grid.shape)
        or not SHA.fullmatch(rows["sha256"])
    ):
        raise ValueError("Invalid row metadata")
    return grid, pictures, rows, identity


def summarize_rows(stream, descriptor, shape, pictures, band):
    """Validate/hash exactly the consumed bytes; keep only two state counters."""
    nx, ny, nz = shape
    capacity = nx * ny * nz
    total, selected = Counter(), Counter()
    sha = hashlib.sha256()
    previous, size, count = -1, 0, 0
    while row := stream.readline(61):
        size += len(row)
        match = ROW.fullmatch(row)
        if not match or size > descriptor["bytes"]:
            raise ValueError("Invalid row encoding or byte length")
        index, surface, free = map(int, match.groups())
        if (
            not previous < index < capacity
            or max(surface, free) > pictures
            or not (surface or free)
        ):
            raise ValueError("Invalid cell order, bounds or picture counts")
        sha.update(row)
        previous = index
        count += 1
        state = "conflicting" if surface and free else "surface" if surface else "free"
        total[state] += 1
        if index // nz % ny == band:
            selected[state] += 1
    if (size, count, sha.hexdigest()) != (
        descriptor["bytes"],
        descriptor["count"],
        descriptor["sha256"],
    ):
        raise ValueError("Coverage row digest, length or count mismatch")
    return tally(total, capacity), tally(selected, nx * nz)


def read_package(source, package, band):
    """Verify source and recorded-anchor observations; not a reconstruction fit."""
    source, package = Path(source), Path(package)
    paths = [package / name for name in (HEADER, ROWS)]
    if (
        package.is_symlink()
        or set(package.iterdir()) != set(paths)
        or any(p.is_symlink() or not p.is_file() for p in paths)
    ):
        raise ValueError("Unexpected coverage package files")
    with paths[0].open("rb") as stream:
        raw = stream.read(MAX_METADATA + 1)
    if len(raw) > MAX_METADATA:
        raise ValueError("Coverage metadata too large")
    try:
        header = json.loads(raw, object_pairs_hook=unique_object)
        grid, pictures, descriptor, identity = check_header(header, source)
    except (KeyError, TypeError, AttributeError, OverflowError) as error:
        raise ValueError("Invalid coverage metadata") from error
    if type(band) is not int or not 0 <= band < grid.shape[1]:
        raise ValueError("Invalid height band")
    with paths[1].open("rb") as stream:
        total, selected = summarize_rows(stream, descriptor, grid.shape, pictures, band)
    if not same_json(source_identity(source, identity["segment"], ["raw_depth"]), identity):
        raise ValueError("Recording changed during coverage verification")
    return dict(
        total_cells=total,
        band_cells=selected,
        band_height_m=[grid.origin[1] + i * grid.spacing[1] for i in (band, band + 1)],
        capture_complete=identity["capture_complete"],
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--segment", type=int, required=True)
    parser.add_argument("--origin", nargs=3, type=float, required=True)
    parser.add_argument("--shape", nargs=3, type=int, required=True)
    parser.add_argument("--cell-m", type=float, required=True)
    parser.add_argument("--band-m", type=float, required=True)
    parser.add_argument("--min-confidence", type=int, default=128)
    parser.add_argument("--margin-m", type=float, default=0.15)
    print(json.dumps(write_package(**vars(parser.parse_args()))))


if __name__ == "__main__":
    main()
