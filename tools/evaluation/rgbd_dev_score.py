"""Observational-only TUM fr1/room score of the pinned #332 development export.

Reference is explicitly separate from the estimator and accepted only by its pinned
digest; no trajectory alignment, rescaling, predicted pose correction or held-out input.
"""

import argparse
import bisect
import hashlib
import json
import re
from collections import Counter
from pathlib import Path

from tools.reconstruction.rgbd_chain import timestamps
from tools.reconstruction.stereo_vo import rigid

MANIFEST_SHA = "4dc70019bb1e005c8877eb0e1af15ecf3bfebed429b584fa0257694148add451"
NATIVE_SHA = "50bfaaac74c1590ec18d8f5e3e6f15ceed3bb1c890c0f73ef0dea56366955f54"
REFERENCE_SHA = "66b6770d887a5a3b69c94c3b186c3f76fe092ca25399772177f41aed984bd1b0"
GAP_NS = 50_000_000


def reference_rows(payload):
    """TUM camera-to-world pose: timestamp, xyz translation, xyzw quaternion."""
    import numpy as np

    times, poses = [], []
    for line in payload.decode("ascii").splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        row = line.split()
        if len(row) != 8 or not re.fullmatch(r"[0-9]+\.[0-9]{1,9}", row[0]):
            raise ValueError("Malformed TUM pose row")
        sec, fraction = row[0].split(".")
        times.append(int(sec) * 1_000_000_000 + int(fraction.ljust(9, "0")))
        poses.append([float(x) for x in row[1:]])
    timestamps(times)
    poses = np.asarray(poses, dtype=float)
    if len(times) < 2 or not np.isfinite(poses).all():
        raise ValueError("Invalid reference poses")
    if np.max(np.abs(np.linalg.norm(poses[:, 3:], axis=1) - 1)) > 0.01:
        raise ValueError("Invalid reference quaternion")
    return times, poses


def reference_at(times, poses, query):
    """Exact samples allowed; otherwise interpolate only strict <50ms brackets."""
    import numpy as np
    from scipy.spatial.transform import Rotation, Slerp

    i = bisect.bisect_left(times, query)
    transform = np.eye(4)
    if i < len(times) and times[i] == query:
        transform[:3, 3] = poses[i, :3]
        transform[:3, :3] = Rotation.from_quat(poses[i, 3:]).as_matrix()
        return transform
    if i == 0 or i == len(times) or times[i] - times[i - 1] >= GAP_NS:
        return None
    fraction = (query - times[i - 1]) / (times[i] - times[i - 1])
    transform[:3, 3] = (1 - fraction) * poses[i - 1, :3] + fraction * poses[i, :3]
    transform[:3, :3] = Slerp([0.0, 1.0], Rotation.from_quat(poses[i - 1 : i + 1, 3:]))(
        [fraction]
    ).as_matrix()[0]
    return transform


def errors(estimate, truth):
    import numpy as np
    from scipy.spatial.transform import Rotation

    return (
        float(np.linalg.norm(estimate[:3, 3] - truth[:3, 3])),
        float(np.degrees(Rotation.from_matrix(estimate[:3, :3] @ truth[:3, :3].T).magnitude())),
    )


def distribution(values):
    import numpy as np

    values = np.asarray(values, dtype=float)
    if not len(values):
        return None
    return dict(
        count=len(values),
        rms=float(np.sqrt(np.mean(values**2))),
        median=float(np.median(values)),
        p95=float(np.percentile(values, 95)),
        maximum=float(values.max()),
    )


def score_rows(rows, at, anchor):

    result = []
    for row in rows:
        t = row["rgb_ns"]
        estimate = row["camera_to_anchor"]
        truth = at(t) if t is not None else None
        pair = (
            None if estimate is None or truth is None else errors(rigid(estimate), anchor @ truth)
        )
        result.append(
            dict(
                timestamp_ns=t,
                pose_present=estimate is not None,
                reference_present=truth is not None,
                translation_m=None if pair is None else pair[0],
                rotation_deg=None if pair is None else pair[1],
            )
        )
    scored = [r for r in result if r["translation_m"] is not None]
    return dict(
        total=len(rows),
        scored=len(scored),
        coverage=len(scored) / len(rows),
        position=distribution([r["translation_m"] for r in scored]),
        rotation=distribution([r["rotation_deg"] for r in scored]),
        endpoint=result[-1] if result[-1]["translation_m"] is not None else None,
        rows=result,
    )


def evaluate(native, keyframes, reference_times, reference_poses):
    import numpy as np

    times = timestamps(r["rgb_ns"] for r in native)
    if native[0]["camera_to_anchor"] is None or not np.allclose(
        rigid(native[0]["camera_to_anchor"]), np.eye(4), atol=1e-8
    ):
        raise ValueError("Missing or shifted first native anchor")
    # Independent reference-only interpolation. Do not select or align estimates.
    cache = {t: reference_at(reference_times, reference_poses, t) for t in times}

    def at(t):
        return cache.get(t)

    if at(times[0]) is None:
        raise ValueError("Missing reference at the fixed first anchor")
    anchor = np.linalg.inv(at(times[0]))
    native_score = score_rows(native, at, anchor)
    key_score = score_rows(keyframes, at, anchor)

    # Relative-factor accuracy is scored even if the global chain subsequently
    # broke. Source→destination convention, no comparison across missing factors.
    edge_rows = []
    counts = Counter()
    for row in native:
        counts[row["factor"]] += 1
        t, prev = row["rgb_ns"], row["previous_paired_rgb_ns"]
        factor = row["source_to_destination"]
        if factor is None:
            continue
        transform = rigid(factor)
        if at(prev) is not None and at(t) is not None:
            pair = errors(transform, np.linalg.inv(at(t)) @ at(prev))
            edge_rows.append(
                dict(previous_ns=prev, current_ns=t, translation_m=pair[0], rotation_deg=pair[1])
            )
    relative = dict(
        attempted=counts["accepted"] + counts["failed"],
        accepted=counts["accepted"],
        scored=len(edge_rows),
        position=distribution([r["translation_m"] for r in edge_rows]),
        rotation=distribution([r["rotation_deg"] for r in edge_rows]),
        rows=edge_rows,
    )

    # Match the recognizer: sum known 1 Hz chain poses, not native hand-shake.
    # An unpaired key picture can have a null pose without breaking the native chain.
    # Actual native-chain loss is irreversible, so there is no later anchored pose.
    known = [
        (i, rigid(row["camera_to_anchor"]))
        for i, row in enumerate(keyframes)
        if row["camera_to_anchor"] is not None
    ]
    walked = dict.fromkeys([known[0][0]], 0.0) if known else {}
    for (i, a), (j, b) in zip(known, known[1:]):
        walked[j] = walked[i] + errors(a, b)[0]

    # All >=20s key pairs; true return opportunity is a separate reference-only label,
    # even when an estimate is unavailable. Not an image recognizer.
    long_pairs = []
    for i, a in enumerate(keyframes):
        for j, b in enumerate(keyframes[i + 1 :], i + 1):
            t0, t1 = a["rgb_ns"], b["rgb_ns"]
            # Actual RGB time where present; scheduled time only for the denominator
            # of missing pictures, never to supply a pose or reference.
            cut0 = a["target_ns"] if t0 is None else t0
            cut1 = b["target_ns"] if t1 is None else t1
            if cut1 - cut0 < 20_000_000_000:
                continue
            row = dict(
                first=i,
                second=j,
                dt_s=(cut1 - cut0) / 1e9,
                walked_m=None,
                translation_m=None,
                rotation_deg=None,
                translation_per_walk=None,
                true_return=None,
            )
            long_pairs.append(row)
            truth_relative = None
            if at(t0) is not None and at(t1) is not None:
                truth_relative = np.linalg.inv(at(t0)) @ at(t1)
                distance, turn = errors(np.eye(4), truth_relative)
                row["true_return"] = distance <= 1.0 and turn <= 30.0
            if (
                a["camera_to_anchor"] is None
                or b["camera_to_anchor"] is None
                or truth_relative is None
                or i not in walked
                or j not in walked
            ):
                continue
            length = walked[j] - walked[i]
            dr, angle = errors(
                np.linalg.inv(rigid(a["camera_to_anchor"])) @ rigid(b["camera_to_anchor"]),
                truth_relative,
            )
            row.update(
                walked_m=length,
                translation_m=dr,
                rotation_deg=angle,
                translation_per_walk=dr / length if length > 1e-9 else None,
            )

    def pair_summary(rows):
        return dict(
            total=len(rows),
            scored=sum(r["translation_m"] is not None for r in rows),
            translation=distribution(
                [r["translation_m"] for r in rows if r["translation_m"] is not None]
            ),
            rotation=distribution(
                [r["rotation_deg"] for r in rows if r["rotation_deg"] is not None]
            ),
            translation_per_walk=distribution(
                [r["translation_per_walk"] for r in rows if r["translation_per_walk"] is not None]
            ),
        )

    return dict(
        native=native_score,
        keyframes=key_score,
        relative=relative,
        long_pairs=dict(
            **pair_summary(long_pairs),
            reference_unavailable=sum(r["true_return"] is None for r in long_pairs),
            true_returns=pair_summary([r for r in long_pairs if r["true_return"] is True]),
            other_reference_pairs=pair_summary(
                [r for r in long_pairs if r["true_return"] is False]
            ),
            rows=long_pairs,
        ),
    )


def pinned_bytes(path, expected):
    payload = Path(path).read_bytes()
    if hashlib.sha256(payload).hexdigest() != expected:
        raise ValueError("Unexpected pinned development input")
    return payload


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("export", type=Path)
    parser.add_argument("reference", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    manifest = json.loads(pinned_bytes(args.export / "manifest.json", MANIFEST_SHA))
    native = json.loads(pinned_bytes(args.export / "native.json", NATIVE_SHA))
    reference = pinned_bytes(args.reference, REFERENCE_SHA)
    times, poses = reference_rows(reference)
    result = evaluate(native, manifest["keyframes"], times, poses)
    result.update(
        manifest_sha256=MANIFEST_SHA,
        native_sha256=NATIVE_SHA,
        reference_sha256=REFERENCE_SHA,
        tools_commit=manifest["tools_commit"],
        scorer_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
    )
    with args.output.open("x", encoding="utf-8") as output:
        json.dump(result, output, indent=2, allow_nan=False)
        output.write("\n")


if __name__ == "__main__":
    main()
