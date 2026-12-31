"""Host reference: count fresh RAW depth observations in an explicit metric ROI."""

import argparse
import hashlib
import json
import math
import struct
from collections import Counter
from pathlib import Path

from tools.capture.depth_replay import depth_replay
from tools.reconstruction.artifact import source_identity
from tools.reconstruction.tsdf import read_replay_frame

# Reference working-memory bound, not a recording-size or duration limit.
MAX_CELLS = 2_000_000


def cell_index(point, shape):
    return tuple(map(math.floor, point)) if all(0 <= p < n for p, n in zip(point, shape)) else None


def ray_cells(start, end, shape):
    """Positive-length intersections of a segment with a half-open unit grid.

    Clip to the ROI first, then split at crossed grid planes. Midpoints avoid
    assigning an isolated corner/edge contact to a cell. Nearly coincident
    crossings are collapsed conservatively rather than carving a sliver.
    """
    direction = tuple(b - a for a, b in zip(start, end))
    if not all(math.isfinite(x) for x in (*start, *end, *direction)):
        raise ValueError("Nonfinite ray")
    lo, hi = 0.0, 1.0
    for a, d, n in zip(start, direction, shape):
        if d == 0:
            if not 0 <= a < n:
                return
        else:
            t0, t1 = sorted((-a / d, (n - a) / d))
            lo, hi = max(lo, t0), min(hi, t1)
    if hi <= lo or not any(direction):
        return
    times = [lo, hi]
    for a, d, n in zip(start, direction, shape):
        if d == 0:
            continue
        low, high = sorted((a + lo * d, a + hi * d))
        for plane in range(max(1, math.floor(low) + 1), min(n, math.ceil(high))):
            t = (plane - a) / d
            if lo < t < hi:
                times.append(t)
    times.sort()
    for a, b in zip(times, times[1:]):
        if b - a <= 1e-12:
            continue
        cell = cell_index(tuple(p + (a + b) / 2 * d for p, d in zip(start, direction)), shape)
        if cell is not None:
            yield cell


class Coverage:
    """Raw observation counts, not a probabilistic occupancy map or floor outline."""

    def __init__(self, origin, shape, cell_m, band_m, min_confidence=128, margin_m=0.15):
        self.origin, self.shape = tuple(origin), tuple(shape)
        self.spacing = (cell_m, band_m, cell_m)
        if not (
            len(self.origin) == len(self.shape) == 3
            and all(type(n) is int and n > 0 for n in self.shape)
            and math.prod(self.shape) <= MAX_CELLS
            and all(math.isfinite(x) for x in (*self.origin, *self.spacing, margin_m))
            and min(self.spacing) > 0
            and 0 < cell_m * cell_m < math.inf
            and math.isfinite(math.prod((self.shape[0], self.shape[2], cell_m, cell_m)))
            and all(
                math.isfinite(a + n * s) and a + s > a
                for a, n, s in zip(self.origin, self.shape, self.spacing)
            )
            and type(min_confidence) is int
            and 1 <= min_confidence <= 255
            and margin_m > 0
        ):
            raise ValueError("Invalid metric ROI or raw-confidence settings")
        self.min_confidence, self.margin_m = min_confidence, margin_m
        self.surface, self.free = Counter(), Counter()
        self.frames = self.valid_pixels = self.invalid_pixels = 0

    def grid_point(self, point):
        result = tuple((p - a) / s for p, a, s in zip(point, self.origin, self.spacing))
        if not all(math.isfinite(x) for x in result):
            raise ValueError("Nonfinite grid coordinate")
        return result

    def integrate(self, depth, width, height, intrinsics, camera_to_anchor, confidence):
        """One native RAW picture, at its own tracked anchor-relative pose."""
        if (
            width <= 0
            or height <= 0
            or len(depth) != width * height
            or confidence is None
            or len(confidence) != len(depth)
        ):
            raise ValueError("RAW depth requires a matching native confidence image")
        fx, fy, cx, cy = (intrinsics[k] for k in ("fx", "fy", "cx", "cy"))
        if not (fx > 0 and fy > 0 and all(math.isfinite(v) for v in (fx, fy, cx, cy))):
            raise ValueError("Invalid depth intrinsics")
        if (
            len(camera_to_anchor) != 4
            or any(len(row) != 4 for row in camera_to_anchor)
            or not all(math.isfinite(v) for row in camera_to_anchor for v in row)
            or list(camera_to_anchor[3]) != [0, 0, 0, 1]
        ):
            raise ValueError("Invalid pose matrix")
        rotation = camera_to_anchor[:3]
        # Replay provides a proper rigid transform, not a fitted scale or shear.
        for i, row in enumerate(rotation):
            for j, other in enumerate(rotation):
                dot = sum(a * b for a, b in zip(row[:3], other[:3]))
                if abs(dot - int(i == j)) > 1e-6:
                    raise ValueError("Nonrigid pose")
        a, b, c = (r[:3] for r in rotation)
        determinant = (
            a[0] * (b[1] * c[2] - b[2] * c[1])
            - a[1] * (b[0] * c[2] - b[2] * c[0])
            + a[2] * (b[0] * c[1] - b[1] * c[0])
        )
        if determinant < 0:
            raise ValueError("Reflected pose")
        start = self.grid_point(tuple(row[3] for row in rotation))
        surfaces, free = set(), set()
        valid = 0
        for i, mm in enumerate(depth):
            if mm <= 0 or confidence[i] < self.min_confidence:
                continue
            valid += 1
            v, u = divmod(i, width)
            z = mm / 1000
            ray = ((u - cx) * z / fx, (v - cy) * z / fy, z)
            delta = tuple(
                sum(x * y for x, y in zip(row[:3], ray)) / s
                for row, s in zip(rotation, self.spacing)
            )
            end = tuple(a + d for a, d in zip(start, delta))
            if not all(math.isfinite(x) for x in end):
                raise ValueError("Nonfinite projected depth")
            hit = cell_index(end, self.shape)
            if hit is not None:
                surfaces.add(hit)
            if z > self.margin_m:
                # The last axial margin is unknown, even when it lies in the ROI.
                # Never mark the measured endpoint cell free from this same ray.
                fraction = 1 - self.margin_m / z
                before = tuple(a + fraction * d for a, d in zip(start, delta))
                free.update(cell for cell in ray_cells(start, before, self.shape) if cell != hit)
        self.surface.update(surfaces)
        self.free.update(free)
        self.frames += 1
        self.valid_pixels += valid
        self.invalid_pixels += len(depth) - valid

    def report(self):
        rows = []
        nx, ny, nz = self.shape
        bands = [Counter() for _ in range(ny)]
        for cell in sorted(self.surface.keys() | self.free.keys()):
            surface, free = self.surface[cell], self.free[cell]
            rows.append([*cell, surface, free])
            state = "conflicting" if surface and free else "surface" if surface else "free"
            bands[cell[1]][state] += 1
        area = self.spacing[0] * self.spacing[2]
        summaries = []
        for i, counts in enumerate(bands):
            counts["unknown"] = nx * nz - sum(counts.values())
            summaries.append(
                dict(
                    height_m=[self.origin[1] + j * self.spacing[1] for j in (i, i + 1)],
                    cells={s: counts[s] for s in ("surface", "free", "conflicting", "unknown")},
                    area_m2={
                        s: counts[s] * area for s in ("surface", "free", "conflicting", "unknown")
                    },
                )
            )
        return dict(
            **self.metadata(),
            row_fields=["x", "y", "z", "surface_pictures", "free_pictures"],
            observed_cells=rows,
            bands=summaries,
        )

    def metadata(self):
        return dict(
            schema_version=1,
            coordinates="observed_anchor_relative_metres",
            source_kind="RAW",
            count_basis="pictures",
            origin_xyz_m=list(self.origin),
            shape_xyz=list(self.shape),
            spacing_xyz_m=list(self.spacing),
            min_raw_confidence=self.min_confidence,
            endpoint_axial_margin_m=self.margin_m,
            pictures=self.frames,
            valid_pixels=self.valid_pixels,
            invalid_pixels=self.invalid_pixels,
        )


def collect_recording(source, *, segment, origin, shape, cell_m, band_m, **settings):
    """Collect the same locked RAW evidence for either output representation."""
    source = Path(source)
    identity = source_identity(source, segment, ["raw_depth"])
    coverage = Coverage(origin, shape, cell_m, band_m, **settings)
    ids = hashlib.sha256()
    with depth_replay(source, segment, ("RAW",)) as (frames, report):
        with (source / "depth.bin").open("rb") as payload:
            for frame in frames:
                depth, width, height, intrinsics, _, confidence = read_replay_frame(payload, frame)
                coverage.integrate(
                    depth, width, height, intrinsics, frame["camera_to_anchor"], confidence
                )
                ids.update(struct.pack("<Q", frame["id"]))
    if not coverage.frames:
        raise ValueError("No fresh tracked RAW depth in selected segment")
    if source_identity(source, segment, ["raw_depth"]) != identity:
        raise ValueError("Recording changed during coverage replay")
    provenance = dict(
        source=identity,
        depth_replay=report,
        selected_ids_sha256_le_u64=ids.hexdigest(),
    )
    return coverage, provenance


def observe_recording(source, output, *, segment, origin, shape, cell_m, band_m, **settings):
    """Standalone report, not a reconstruction envelope or accepted plan."""
    source, output = Path(source), Path(output)
    if output.resolve().is_relative_to(source.resolve()) or output.exists():
        raise ValueError("Choose a new report file outside the recording")
    coverage, provenance = collect_recording(
        source,
        segment=segment,
        origin=origin,
        shape=shape,
        cell_m=cell_m,
        band_m=band_m,
        **settings,
    )
    result = dict(**coverage.report(), **provenance)
    created = False
    try:
        with output.open("x", encoding="utf-8") as stream:
            created = True
            json.dump(result, stream, allow_nan=False, separators=(",", ":"))
            stream.write("\n")
    except BaseException:
        if created:
            output.unlink()
        raise
    return result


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
    args = parser.parse_args()
    result = observe_recording(**vars(args))
    print(json.dumps({key: value for key, value in result.items() if key != "observed_cells"}))


if __name__ == "__main__":
    main()
