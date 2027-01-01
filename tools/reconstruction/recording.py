"""Build a local candidate package from one recorded depth source and anchor segment."""

import argparse
import hashlib
import itertools
import json
import math
import shutil
import struct
from pathlib import Path

from tools.capture.depth_replay import depth_replay, pinhole_transforms, rotate
from tools.capture.reader import POSE_FIELDS, integer, read_capture, rows, transform
from tools.reconstruction.artifact import create_manifest, source_identity, verify_manifest
from tools.reconstruction.tsdf import TSDF, read_replay_frame, write_ply
from tools.reconstruction.wall_proposals import proposals

# Conservative route evidence only. A discontinuity must never create a veto
# edge across unknown space. These thresholds do not estimate true motion.
ROUTE_GAP_NS = 250_000_000
ROUTE_STEP_M = 0.5
MAX_TILT_DEGREES = 1.0


def refuse_tilt(source, segment, summary):
    """The app's anchor keeps the tilt the phone had when the recording began, and a floor height
    means nothing in tilted axes. Only the app levels them (#410). Every pose counts, also those
    that no route uses, because a picture may."""
    for row in itertools.islice(
        rows(source / "poses.csv", POSE_FIELDS, summary["complete"]), summary["pose_count"]
    ):
        anchor = transform(row, "anchor_")
        if integer(row, "segment") != segment or anchor is None:
            continue
        if rotate(anchor[3:], (0, 1, 0))[1] < math.cos(math.radians(MAX_TILT_DEGREES)):
            raise ValueError("The recording's axes are tilted. Level them first, see #410")


def tracked_stretches(source, segment, summary):
    """Tracked camera places without a break, as lists of (pose ID, (x, y, z)). Lost tracking,
    a time gap and a jump each start a new list."""
    last_frame = last_elapsed = None
    stretches, whole = [], False
    for row in itertools.islice(
        rows(source / "poses.csv", POSE_FIELDS, summary["complete"]), summary["pose_count"]
    ):
        camera = transform(row)
        anchor = transform(row, "anchor_")
        timestamp = integer(row, "frame_ns", optional=True)
        elapsed = integer(row, "elapsed_ns")
        if (
            row["tracking"] != "TRACKING"
            or integer(row, "segment") != segment
            or camera is None
            or anchor is None
            or timestamp is None
            or (last_frame is not None and (timestamp <= last_frame or elapsed <= last_elapsed))
        ):
            whole = False
            continue
        c2a, _ = pinhole_transforms(camera, anchor)
        xyz = tuple(axis[3] for axis in c2a[:3])
        if not (
            whole
            and timestamp - last_frame <= ROUTE_GAP_NS
            and elapsed - last_elapsed <= ROUTE_GAP_NS
            and math.dist(stretches[-1][-1][1], xyz) <= ROUTE_STEP_M
        ):
            stretches.append([])
        stretches[-1].append((integer(row, "id"), xyz))
        last_frame, last_elapsed, whole = timestamp, elapsed, True
    return stretches


def observed_route_edges(source, segment, summary):
    edges = []
    for stretch in tracked_stretches(source, segment, summary):
        for (_, (ax, _, az)), (_, (bx, _, bz)) in itertools.pairwise(stretch):
            if (ax, az) != (bx, bz):
                edges.append(((ax, az), (bx, bz)))
    return edges


def capture_reasons(summary, dropped):
    """Why a result can only be partial, as far as the recording itself says."""
    drops = {key: summary.get(key, 0) for key in dropped}
    reasons = []
    if not summary["complete"]:
        reasons.append("recovered_recording")
    elif summary.get("reason") != "STOPPED":
        reasons.append("recording_stop_reason")
    if any(drops.values()):
        reasons.append("recording_reported_drops")
    return reasons, drops


def reconstruct(
    source, output, *, segment, kind, bounds, floor_y, voxel=0.1, truncation=0.25, min_weight=1.0
):
    source, output = Path(source), Path(output)
    if output.exists():
        raise FileExistsError(output)
    if output.resolve().is_relative_to(source.resolve()) or source.resolve().is_relative_to(
        output.resolve()
    ):
        raise ValueError("Use a new result directory outside the recording")
    if (
        kind not in ("RAW", "SMOOTHED")
        or len(bounds) != 6
        or not math.isfinite(floor_y)
        or not math.isfinite(min_weight)
        or min_weight <= 0
    ):
        raise ValueError("Select exactly one depth source and finite reconstruction settings")
    inputs = ["raw_depth" if kind == "RAW" else "smoothed_depth"]
    identity = source_identity(source, segment, inputs)
    summary = read_capture(source)
    refuse_tilt(source, segment, summary)
    grid = TSDF(bounds[:3], bounds[3:], voxel, truncation)
    ids = hashlib.sha256()
    first = last = None
    with depth_replay(source, segment, (kind,)) as (frames, report):
        with (source / "depth.bin").open("rb") as payload:
            for frame in frames:
                grid.integrate(*read_replay_frame(payload, frame))
                frame_id = frame["id"]
                ids.update(struct.pack("<Q", frame_id))
                if first is None:
                    first = frame_id
                last = frame_id
    if first is None:
        raise ValueError("No fresh calibrated depth frames for selected segment/source")
    surface = list(grid.surface_points(min_weight))
    edges = observed_route_edges(source, segment, summary)
    plan = proposals(surface, floor_y=floor_y, route_segments=edges)
    selected = report["by_kind"][kind]
    partial_reasons, drops = capture_reasons(
        summary, ("dropped_poses", "dropped_depth", "dropped_" + inputs[0])
    )
    if any(
        selected[key] for key in ("excluded_no_pose", "excluded_missing_pose", "excluded_no_anchor")
    ):
        partial_reasons.append("unregistered_depth")
    if not edges:
        partial_reasons.append("no_route_evidence")
    if not surface:
        partial_reasons.append("no_supported_surface")
    if not plan["walls_xz_m"]:
        partial_reasons.append("no_wall_candidates")
    status = "partial" if partial_reasons else "complete"
    settings = dict(
        bounds_m=list(bounds),
        voxel_m=voxel,
        truncation_m=truncation,
        min_weight=min_weight,
        kind=kind,
        depth_replay=report,
        capture_stop_reason=summary.get("reason"),
        capture_global_drops=drops,
        partial_reasons=partial_reasons,
        selected_ids_sha256_le_u64=ids.hexdigest(),
        first_selected_id=first,
        last_selected_id=last,
        grid_shape=list(grid.shape),
        observed_voxels=grid.observed_count(),
        surface_vertices=len(surface),
        wall_candidates=len(plan["walls_xz_m"]),
        wall_settings=plan["settings"],
        route_edges=len(edges),
        route_max_gap_ns=ROUTE_GAP_NS,
        route_max_step_m=ROUTE_STEP_M,
    )
    # Own only this new directory; preserve the immutable source on every path.
    output.mkdir(mode=0o700)
    try:
        write_ply(output / "surface.ply", surface)
        with (output / "plan.json").open("x", encoding="utf-8") as stream:
            json.dump(plan, stream, indent=2, allow_nan=False)
            stream.write("\n")
        create_manifest(
            source,
            output,
            segment,
            inputs,
            "projective-tsdf-wall-face",
            "reference-1",
            settings,
            status,
            "recorded",
            [
                dict(kind="surface_points", path="surface.ply", evidence="measured", models=[]),
                dict(kind="wall_proposals", path="plan.json", evidence="measured", models=[]),
            ],
        )
        manifest = json.loads((output / "reconstruction.json").read_text())
        if manifest["source"] != identity:
            raise ValueError("Source recording changed during reconstruction")
        verified = verify_manifest(source, output)
        return dict(
            **verified,
            selected_frames=selected["selected"],
            surface_vertices=len(surface),
            wall_candidates=len(plan["walls_xz_m"]),
            route_edges=len(edges),
        )
    except BaseException:
        shutil.rmtree(output)
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--segment", type=int, required=True)
    parser.add_argument("--kind", choices=("RAW", "SMOOTHED"), required=True)
    parser.add_argument("--bounds", type=float, nargs=6, required=True)
    parser.add_argument("--floor-y", type=float, required=True)
    parser.add_argument("--voxel", type=float, default=0.1)
    parser.add_argument("--truncation", type=float, default=0.25)
    parser.add_argument("--min-weight", type=float, default=1.0)
    args = parser.parse_args()
    print(
        json.dumps(
            reconstruct(
                args.source,
                args.output,
                segment=args.segment,
                kind=args.kind,
                bounds=args.bounds,
                floor_y=args.floor_y,
                voxel=args.voxel,
                truncation=args.truncation,
                min_weight=args.min_weight,
            ),
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
