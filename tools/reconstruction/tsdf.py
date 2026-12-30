"""Small CPU projective TSDF reference for calibrated metric depth, not an app engine."""

from array import array
import argparse
import json
import math
from pathlib import Path
import struct
import time


class TSDF:
    """Dense, explicitly bounded voxel grid. Unobserved cells have weight zero."""

    def __init__(self, lo, hi, voxel_m, truncation_m):
        if not (
            len(lo) == len(hi) == 3
            and all(math.isfinite(x) for x in (*lo, *hi, voxel_m, truncation_m))
            and voxel_m > 0
            and truncation_m >= voxel_m
            and all(a < b for a, b in zip(lo, hi))
        ):
            raise ValueError("Invalid metric grid or truncation")
        self.voxel_m = voxel_m
        self.truncation_m = truncation_m
        self.shape = tuple(math.ceil((b - a) / voxel_m) for a, b in zip(lo, hi))
        self.axes = tuple(
            [a + (i + 0.5) * voxel_m for i in range(n)] for a, n in zip(lo, self.shape)
        )
        size = math.prod(self.shape)
        self.sums = array("f", [0]) * size
        self.weights = array("f", [0]) * size

    def integrate(self, depth_mm, width, height, intrinsics, world_to_camera, confidence=None):
        """Project voxel centres; positive before observed surface, negative just behind."""
        if width <= 0 or height <= 0 or len(depth_mm) != width * height:
            raise ValueError("Invalid depth raster")
        if confidence is not None and len(confidence) != len(depth_mm):
            raise ValueError("Confidence dimensions differ")
        fx, fy, cx, cy = (intrinsics[k] for k in ("fx", "fy", "cx", "cy"))
        if not (fx > 0 and fy > 0 and all(math.isfinite(v) for v in (fx, fy, cx, cy))):
            raise ValueError("Invalid intrinsics")
        if (
            len(world_to_camera) != 4
            or any(len(row) != 4 for row in world_to_camera)
            or not all(math.isfinite(v) for row in world_to_camera for v in row)
            or list(world_to_camera[3]) != [0, 0, 0, 1]
        ):
            raise ValueError("Invalid camera matrix")
        a, b, c = world_to_camera[:3]
        mu = self.truncation_m
        sums, weights = self.sums, self.weights
        xs, ys, zs = self.axes
        nx, ny, nz = self.shape
        # The outer terms are constant for every Z in a column.
        for ix, x in enumerate(xs):
            ax, bx, cx0 = a[0] * x + a[3], b[0] * x + b[3], c[0] * x + c[3]
            for iy, y in enumerate(ys):
                ax0, bx0, cz0 = ax + a[1] * y, bx + b[1] * y, cx0 + c[1] * y
                offset = (ix * ny + iy) * nz
                for iz, z in enumerate(zs):
                    camera_z = cz0 + c[2] * z
                    if camera_z <= 0:
                        continue
                    u = math.floor(fx * (ax0 + a[2] * z) / camera_z + cx + 0.5)
                    v = math.floor(fy * (bx0 + b[2] * z) / camera_z + cy + 0.5)
                    if not (0 <= u < width and 0 <= v < height):
                        continue
                    pixel = v * width + u
                    observed = depth_mm[pixel]
                    weight = confidence[pixel] / 255 if confidence is not None else 1.0
                    if observed <= 0 or weight <= 0:
                        continue
                    distance = observed / 1000 - camera_z
                    if distance < -mu:
                        continue  # Behind the surface is unknown, not occupied indefinitely.
                    index = offset + iz
                    sums[index] += min(1.0, distance / mu) * weight
                    weights[index] += weight

    def surface_points(self, min_weight=1.0):
        """Interpolate supported sign changes only; never bridge an unknown neighbour."""
        if not math.isfinite(min_weight) or min_weight <= 0:
            raise ValueError("Positive finite minimum support required")
        nx, ny, nz = self.shape
        strides = (ny * nz, nz, 1)
        for ix, x in enumerate(self.axes[0]):
            for iy, y in enumerate(self.axes[1]):
                for iz, z in enumerate(self.axes[2]):
                    index = (ix * ny + iy) * nz + iz
                    weight = self.weights[index]
                    if weight < min_weight:
                        continue
                    value = self.sums[index] / weight
                    if value == 0:
                        yield (x, y, z)
                        continue
                    for axis, (i, n, stride) in enumerate(zip((ix, iy, iz), self.shape, strides)):
                        if i + 1 == n:
                            continue
                        other = index + stride
                        other_weight = self.weights[other]
                        if other_weight < min_weight:
                            continue
                        other_value = self.sums[other] / other_weight
                        if value * other_value >= 0:
                            continue
                        fraction = value / (value - other_value)
                        point = [x, y, z]
                        point[axis] += fraction * self.voxel_m
                        yield tuple(point)

    def observed_count(self):
        return sum(weight > 0 for weight in self.weights)


def read_u16(path, count):
    payload = path.read_bytes()
    if len(payload) != count * 2:
        raise ValueError(f"Incorrect raster byte count: {path.name}")
    return struct.unpack(f"<{count}H", payload)


def fixture_file(directory, name):
    """Fixture file references are plain names inside the provided directory."""
    if not isinstance(name, str) or Path(name).name != name or name in ("", ".", ".."):
        raise ValueError("Invalid fixture filename")
    path = directory / name
    if not path.resolve().is_relative_to(directory.resolve()):
        raise ValueError("Fixture file escapes source directory")
    return path


def fixture_frames(directory, *, dense_oracle=False, pose_overrides=None):
    """Only explicit oracle mode reads dense truth as input; default uses sparse/confidence."""
    directory = Path(directory)
    manifest = json.loads((directory / "fixture.json").read_text())
    width, height = manifest["width"], manifest["height"]
    estimates = None
    if pose_overrides is not None:
        from tools.evaluation.pose import load_overrides

        _, estimates = load_overrides(directory, pose_overrides)
        if len(estimates) != len(manifest["frames"]):
            raise ValueError("TSDF pose overrides must cover every fixture frame")
    for frame in manifest["frames"]:
        files = frame["files"]
        key = "depth" if dense_oracle else "sparse"
        depth = read_u16(fixture_file(directory, files[key]), width * height)
        confidence = (
            None if dense_oracle else fixture_file(directory, files["confidence"]).read_bytes()
        )
        matrix = (
            frame["anchor_to_camera"]
            if estimates is None
            else estimates[(frame["segment"], frame["pose_id"])]["anchor_to_camera"]
        )
        yield depth, width, height, frame["intrinsics"], matrix, confidence


def read_replay_frame(payload, frame):
    count = frame["width"] * frame["height"]
    payload.seek(frame["depth_offset"])
    depth = struct.unpack(f"<{count}H", payload.read(frame["depth_bytes"]))
    confidence = None
    if frame["confidence_offset"] is not None:
        payload.seek(frame["confidence_offset"])
        confidence = payload.read(frame["confidence_bytes"])
    return (
        depth,
        frame["width"],
        frame["height"],
        frame["intrinsics"],
        frame["anchor_to_camera"],
        confidence,
    )


def replay_frames(directory, segment, kind):
    """Replay one selected source/segment from immutable capture metadata; no mixed grids."""
    from tools.capture.depth_replay import depth_replay

    directory = Path(directory)
    with depth_replay(directory, segment, (kind,)) as (frames, _):
        with (directory / "depth.bin").open("rb") as payload:
            for frame in frames:
                yield read_replay_frame(payload, frame)


def write_ply(output, points):
    # Count before heading; this is a bounded host experiment, not a capture export.
    with Path(output).open("x", encoding="ascii") as out:
        out.write("ply\nformat ascii 1.0\n")
        out.write(f"element vertex {len(points)}\n")
        out.write("property float x\nproperty float y\nproperty float z\nend_header\n")
        for point in points:
            out.write(" ".join(f"{x:.6f}" for x in point) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument(
        "--bounds",
        type=float,
        nargs=6,
        required=True,
        metavar=("XMIN", "YMIN", "ZMIN", "XMAX", "YMAX", "ZMAX"),
    )
    parser.add_argument("--voxel", type=float, default=0.1)
    parser.add_argument("--truncation", type=float, default=0.25)
    parser.add_argument("--min-weight", type=float, default=1.0)
    parser.add_argument("--segment", type=int)
    parser.add_argument("--kind", choices=("RAW", "SMOOTHED"), default="RAW")
    parser.add_argument("--dense-oracle", action="store_true")
    parser.add_argument(
        "--pose-overrides", type=Path, help="Explicit synthetic fixture pose estimates"
    )
    args = parser.parse_args()
    if args.output.exists() or args.output.resolve().is_relative_to(args.directory.resolve()):
        parser.error("Choose a new output file outside the source directory.")
    if args.segment is not None and (args.dense_oracle or args.pose_overrides is not None):
        parser.error("Dense oracle and pose overrides apply only to synthetic fixtures.")
    grid = TSDF(args.bounds[:3], args.bounds[3:], args.voxel, args.truncation)
    frames = (
        fixture_frames(
            args.directory, dense_oracle=args.dense_oracle, pose_overrides=args.pose_overrides
        )
        if args.segment is None
        else replay_frames(args.directory, args.segment, args.kind)
    )
    count = 0
    start = time.monotonic()
    for frame in frames:
        grid.integrate(*frame)
        count += 1
    if not count:
        raise ValueError("No eligible depth frames")
    points = list(grid.surface_points(args.min_weight))
    write_ply(args.output, points)
    print(
        json.dumps(
            dict(
                frames=count,
                source="dense_oracle"
                if args.dense_oracle
                else ("synthetic_sparse" if args.segment is None else args.kind),
                pose_source="overrides"
                if args.pose_overrides
                else ("fixture_truth" if args.segment is None else "recorded"),
                shape=grid.shape,
                observed_voxels=grid.observed_count(),
                vertices=len(points),
                elapsed_s=round(time.monotonic() - start, 3),
                grid_bytes=len(grid.sums) * grid.sums.itemsize * 2,
            )
        )
    )


if __name__ == "__main__":
    main()
