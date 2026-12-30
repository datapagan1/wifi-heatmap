"""Score a synthetic fixture surface point set in the known metric anchor frame."""

import argparse
import hashlib
from collections import defaultdict
import json
import math
from pathlib import Path
import statistics

from tools.evaluation.fixture import fixture_condition, scene, validate_geometry
from tools.reconstruction.tsdf import fixture_file, read_u16


def read_ply(path):
    """Read the ASCII XYZ point format emitted by the reference (no faces/features)."""
    with Path(path).open(encoding="ascii") as stream:
        if stream.readline().strip() != "ply" or stream.readline().strip() != "format ascii 1.0":
            raise ValueError("Expected ASCII XYZ PLY")
        header = stream.readline().split()
        if len(header) != 3 or header[:2] != ["element", "vertex"]:
            raise ValueError("Expected vertex count")
        count = int(header[2])
        if count < 0:
            raise ValueError("Invalid vertex count")
        for axis in "xyz":
            if stream.readline().strip() != f"property float {axis}":
                raise ValueError("Expected XYZ properties")
        if stream.readline().strip() != "end_header":
            raise ValueError("Expected XYZ-only PLY")
        result = []
        for _ in range(count):
            values = tuple(float(v) for v in stream.readline().split())
            if len(values) != 3 or not all(math.isfinite(v) for v in values):
                raise ValueError("Nonfinite or incomplete point")
            result.append(values)
        if stream.read().strip():
            raise ValueError("Unexpected trailing PLY data")
    return result


def distance_to_surface(point, surface):
    return math.sqrt(
        sum(
            (v - surface.position) ** 2 if i == surface.axis else max(lo - v, 0, v - hi) ** 2
            for i, (v, lo, hi) in enumerate(zip(point, surface.lo, surface.hi))
        )
    )


def cell(point, size):
    return tuple(math.floor(x / size) for x in point)


def representatives(points, size):
    """One reproducible supplied point per voxel, nearest its centre."""
    chosen = {}
    for p in points:
        key = cell(p, size)
        centre = tuple((v + 0.5) * size for v in key)
        candidate = (math.dist(p, centre), tuple(p))
        if key not in chosen or candidate < chosen[key]:
            chosen[key] = candidate
    return [chosen[key][1] for key in sorted(chosen)]


def precision(points, surfaces, threshold):
    errors = [min(distance_to_surface(p, s) for s in surfaces) for p in points]
    return dict(
        count=len(errors),
        fraction=sum(e <= threshold for e in errors) / len(errors) if errors else None,
        median_m=statistics.median(errors) if errors else None,
    )


def reaches(point, bins, threshold):
    ix, iy, iz = cell(point, threshold)
    for x in range(ix - 1, ix + 2):
        for y in range(iy - 1, iy + 2):
            for z in range(iz - 1, iz + 2):
                for candidate in bins.get((x, y, z), ()):
                    if math.dist(point, candidate) <= threshold:
                        return True
    return False


def coverage(points, truth, threshold):
    bins = defaultdict(list)
    for p in points:
        bins[cell(p, threshold)].append(p)
    by_label = defaultdict(lambda: [0, 0])
    for (label, _), p in truth.items():
        by_label[label][0] += 1
        by_label[label][1] += reaches(p, bins, threshold)
    count = sum(x[0] for x in by_label.values())
    hits = sum(x[1] for x in by_label.values())
    return dict(
        visible_samples=count,
        fraction=hits / count if count else None,
        by_label={
            str(k): dict(samples=n, fraction=h / n) for k, (n, h) in sorted(by_label.items())
        },
    )


def visible_truth(directory, sample_voxel):
    """Deduplicate visible ground-truth measurements per surface label and voxel."""
    directory = Path(directory)
    manifest = json.loads((directory / "fixture.json").read_text())
    width, height = manifest["width"], manifest["height"]
    truth = {}
    for f in manifest["frames"]:
        k, matrix = f["intrinsics"], f["camera_to_anchor"]
        depth = read_u16(fixture_file(directory, f["files"]["depth"]), width * height)
        labels = fixture_file(directory, f["files"]["labels"]).read_bytes()
        if len(labels) != len(depth):
            raise ValueError("Incorrect label raster")
        for i, (z_mm, label) in enumerate(zip(depth, labels)):
            if z_mm == 0 or label == 0:
                continue
            z = z_mm / 1000
            x, y = i % width, i // width
            camera = ((x - k["cx"]) * z / k["fx"], (y - k["cy"]) * z / k["fy"], z, 1)
            point = tuple(sum(a * b for a, b in zip(row, camera)) for row in matrix[:3])
            truth.setdefault((label, cell(point, sample_voxel)), point)
    return manifest, truth


def report(directory, points, thresholds, sample_voxel=0.05):
    if not (
        sample_voxel > 0
        and math.isfinite(sample_voxel)
        and thresholds
        and all(t > 0 and math.isfinite(t) for t in thresholds)
    ):
        raise ValueError("Positive finite distance thresholds required")
    payload = (Path(directory) / "fixture.json").read_bytes()
    manifest = json.loads(payload)
    layout, thickness = validate_geometry(manifest)
    _, truth = visible_truth(directory, sample_voxel)
    surfaces = scene(manifest["furnished"], thickness, layout)
    sampled = representatives(points, sample_voxel)
    return dict(
        layout=layout,
        partition_thickness_m=thickness,
        fixture_sha256=hashlib.sha256(payload).hexdigest(),
        condition=fixture_condition(manifest),
        sample_voxel_m=sample_voxel,
        raw_vertices=len(points),
        evaluated_vertices=len(sampled),
        thresholds=[
            dict(
                threshold_m=t,
                precision=precision(sampled, surfaces, t),
                visible_coverage=coverage(sampled, truth, t),
            )
            for t in thresholds
        ],
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixture", type=Path)
    parser.add_argument("surface", type=Path)
    parser.add_argument("--threshold", type=float, nargs="+", default=[0.1, 0.2])
    parser.add_argument("--sample-voxel", type=float, default=0.05)
    args = parser.parse_args()
    print(
        json.dumps(
            report(args.fixture, read_ply(args.surface), args.threshold, args.sample_voxel),
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
