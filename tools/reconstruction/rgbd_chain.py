"""Host-only timestamp, calibration and chain rules for the RGB-D revisit benchmark (#239).

No image resampling, reference trajectory, loop recognition or interpolation of missing poses.
Transforms returned by the adjacent-frame estimator map source camera coordinates to destination
camera coordinates (OpenCV x-right, y-down, z-forward). The anchored pose maps camera to
the first camera; a failed factor permanently removes the global anchor for subsequent frames.
"""

import bisect
import hashlib
import json
import re

from tools.reconstruction.stereo_vo import rigid

SECOND_NS = 1_000_000_000
PAIR_NS = 20_000_000
GAP_NS = 100_000_000
V3_A_GAP_NS = 110_000_000
V3_A = "v3-a-tum-metadata"
# Approved metadata-only prefix, full RGB/depth counts, keyframe count.
# Neither reference poses nor image-derived results were used to select these.
V3_A_SOURCES = {
    "freiburg3_long_office_household": (
        3,
        1341847980822978000,
        2585,
        2509,
        88,
        "a73ccdef84a0a2283f3937753986677e534bd39d6290cbeb9c8f84525ed4ef5d",
    ),
    "freiburg3_nostructure_texture_near_withloop": (
        4,
        1341840083926071000,
        1682,
        1648,
        57,
        "2a4e223e69366880d39563200a22c8a96894918d6065a4474bf89c48596b816f",
    ),
    "freiburg3_nostructure_notexture_near_withloop": (
        5,
        1341840943154503000,
        1125,
        1102,
        38,
        "cef8d7bee80595c7c34cb1083c900bb8d182defa2da24e913e5272c911a2ff56",
    ),
}


def calibration(sequence):
    """Publisher calibration and registered PNG axial depth scale, hashed as canonical JSON."""
    synthetic = re.fullmatch(r"synthetic-(twins-)?[1-9][0-9]{4}", sequence)
    if sequence == "freiburg1_room":
        intrinsics = [517.3, 516.5, 318.6, 255.3]
        distortion = [0.2624, -0.9531, -0.0054, 0.0026, 1.1633]
    elif sequence in (
        "freiburg3_long_office_household",
        "freiburg3_nostructure_texture_near_withloop",
        "freiburg3_nostructure_notexture_near_withloop",
    ):
        intrinsics = [535.4, 539.2, 320.1, 247.6]
        distortion = [0.0] * 5
    elif synthetic:
        intrinsics = [320.0, 320.0, 319.5, 239.5]
        distortion = [0.0] * 5
    else:
        raise ValueError("Unknown frozen RGB-D sequence")
    data = dict(
        sequence=sequence,
        size=[640, 480],
        intrinsics_fx_fy_cx_cy=intrinsics,
        distortion_k1_k2_p1_p2_k3=distortion,
        depth_unit_m=0.001 if synthetic else 0.0002,
        missing_depth=0,
        depth_registered=True,
        source=(
            "tools/evaluation/fixture.py"
            if synthetic
            else "https://cvg.cit.tum.de/data/datasets/rgbd-dataset/file_formats"
        ),
    )
    return data, hashlib.sha256(
        json.dumps(data, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()
    ).hexdigest()


def timestamps(values):
    values = tuple(values)
    if (
        not values
        or any(type(t) is not int or not 0 < t <= 2**63 - 1 for t in values)
        or any(a >= b for a, b in zip(values, values[1:]))
    ):
        raise ValueError("Expected strictly increasing positive integer nanosecond timestamps")
    return values


def nearest(values, t):
    i = bisect.bisect_left(values, t)
    return min(values[max(0, i - 1) : i + 1], key=lambda v: (abs(t - v), v))


def pairs(rgb, depth, *, keyframes=False):
    """Preserve every native RGB row or each fixed 1 Hz target, with refusal provenance."""
    rgb, depth = timestamps(rgb), timestamps(depth)
    targets = range(rgb[0], rgb[-1] + 1, SECOND_NS) if keyframes else rgb
    used_rgb, used_depth = set(), set()
    rows = []
    for target in targets:
        t = nearest(rgb, target) if keyframes else target
        row = dict(target_ns=target, rgb_ns=None, depth_ns=None, status="missing_rgb")
        rows.append(row)
        if abs(t - target) > PAIR_NS or t in used_rgb:
            continue
        row["rgb_ns"] = t
        used_rgb.add(t)
        d = nearest(depth, t)
        if abs(d - t) > PAIR_NS:
            row["status"] = "missing_depth"
        elif d in used_depth:
            row["status"] = "duplicate_depth"
        else:
            row.update(depth_ns=d, status="paired")
            used_depth.add(d)
    return rows


def v3_a_timing(sequence, rgb, depth):
    """Use only the agreed publisher-specific metadata trim, preserving the full suffix."""
    if sequence not in V3_A_SOURCES:
        raise ValueError("No v3 A timing policy for this sequence")
    prefix, first, nrgb, ndepth, key_count, expected_digest = V3_A_SOURCES[sequence]
    rgb, depth = timestamps(rgb), timestamps(depth)
    digest = hashlib.sha256(json.dumps([rgb, depth], separators=(",", ":")).encode()).hexdigest()
    if (
        digest != expected_digest
        or (len(rgb), len(depth)) != (nrgb, ndepth)
        or rgb[prefix] != first
    ):
        raise ValueError("Camera indexes differ from audited v3 A schedule")
    suffix = rgb[prefix:]
    native = pairs(suffix, depth)
    if native[0]["status"] != "paired" or len(pairs(suffix, depth, keyframes=True)) != key_count:
        raise ValueError("Audited v3 A anchor or keyframe count differs")
    paired = [r["rgb_ns"] for r in native if r["status"] == "paired"]
    margin_gaps = [
        dict(before_ns=a, after_ns=b, elapsed_ns=b - a)
        for a, b in zip(paired, paired[1:])
        if GAP_NS < b - a <= V3_A_GAP_NS
    ]
    return dict(
        protocol=V3_A,
        index_timestamps_sha256=digest,
        prefix_rgb_rows=prefix,
        first_rgb_ns=first,
        max_native_gap_ns=V3_A_GAP_NS,
        rgb_ns=list(rgb),
        depth_ns=list(depth),
        margin_gaps=margin_gaps,
    )


def compose_chain(native_rows, estimate, *, gap_ns=GAP_NS):
    """Attempt each adjacent actually paired observation once; preserve all input rows.

    estimate(previous, current) returns a proper source-to-destination 4x4 rigid transform,
    or None for a refused factor. The caller handles expected geometric refusals; unexpected
    estimator exceptions and malformed transforms are errors, never silently missing data.
    """
    import numpy as np

    if gap_ns not in (GAP_NS, V3_A_GAP_NS):
        raise ValueError("Unknown native gap policy")
    native_rows = list(native_rows)
    timestamps(row["rgb_ns"] for row in native_rows)
    previous = None
    anchored = None
    segment = 0
    results = []
    for row in native_rows:
        out = dict(row, factor="skipped_input", segment=None, camera_to_anchor=None)
        results.append(out)
        if row["status"] != "paired":
            continue
        if previous is None:
            # A missing initial RGB-D pair must not silently shift the fixed first anchor.
            if len(results) == 1:
                anchored = np.eye(4)
                out["factor"] = "anchor"
            else:
                segment += 1
                out["factor"] = "missing_anchor"
        elif row["rgb_ns"] - previous["rgb_ns"] > gap_ns:
            segment += 1
            anchored = None
            out["factor"] = "gap"
        else:
            transform = estimate(previous, row)
            if transform is None:
                segment += 1
                anchored = None
                out["factor"] = "failed"
            else:
                transform = rigid(transform)
                if anchored is not None:
                    anchored = anchored @ np.linalg.inv(transform)
                out["factor"] = "accepted"
        out["segment"] = segment
        if anchored is not None:
            out["camera_to_anchor"] = anchored.tolist()
        previous = row
    return results


def keyframe_chain(native_results, key_rows):
    """Attach the exact native RGB pose, never an interpolation or a re-anchored segment.

    Interval counts use consecutive chosen RGB timestamps; if a target lacks RGB,
    use the target timestamp as its cut. Native samples after the last cut remain in
    the native report. Both accepted and failed factors are attempts; gaps are separate.
    Keyframe and native pairing are independent; export both statuses and a reason
    for every missing anchor, including when a native neighbour used the depth first.
    """
    native_times = [r["rgb_ns"] for r in native_results]
    timestamps(native_times)
    by_time = dict(zip(native_times, native_results))
    prior = 0
    result = []
    for row in key_rows:
        cut = row["rgb_ns"] if row["rgb_ns"] is not None else row["target_ns"]
        end = bisect.bisect_right(native_times, cut)
        counts = dict.fromkeys(
            ("anchor", "missing_anchor", "skipped_input", "accepted", "failed", "gap"), 0
        )
        for native in native_results[prior:end]:
            counts[native["factor"]] += 1
        counts["attempted"] = counts["accepted"] + counts["failed"]
        prior = end
        entry = by_time.get(row["rgb_ns"], {})
        pose = entry.get("camera_to_anchor") if row["status"] == "paired" else None
        if row["status"] != "paired":
            refusal = "key_" + row["status"]
        elif not entry:
            refusal = "missing_native_row"
        elif entry["status"] != "paired":
            refusal = "native_" + entry["status"]
        elif pose is None:
            refusal = "unanchored_chain"
        else:
            refusal = None
        result.append(
            dict(
                row,
                camera_to_anchor=pose,
                segment=entry.get("segment"),
                native_status=entry.get("status"),
                native_factor=entry.get("factor"),
                pose_refusal=refusal,
                native_factors=counts,
            )
        )
    return result
