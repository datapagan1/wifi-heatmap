"""Score frozen paired camera estimates without fitting or selecting any edge."""

import argparse
import json
from collections import Counter
from itertools import product
from pathlib import Path

from tools.reconstruction.stereo_residuals import residual_vectors
from tools.reconstruction.tumvi import POSE_HEADER, identity, read_csv

TRANSLATION_M = 0.030
ROTATION_DEG = 1.5
MAX_WRONG_INCREASE_PP = 5
MIN_SUSTAINED_COVERAGE = 0.5
GRID_INTERVALS = 120
WINDOW = dict(start_seconds=5, duration_seconds=30, grid_hz=4)
GUIDED = dict(
    method="epipolar_guided_mutual_ratio", max_symmetric_point_line_distance_px=2.0, ratio=0.75
)


def quality(estimate, times, reference):
    import numpy as np

    translations, rotations, _, _ = residual_vectors(estimate, times, reference)
    grid = estimate["timestamps_ns"]
    total = len(grid) - 1
    rows = []
    missing_reasons = Counter()
    longest_ns = gap_ns = correct = 0
    for i, edge in enumerate(estimate["edges"]):
        if i not in translations:
            missing_reasons[edge.get("reason", "missing_transform")] += 1
            gap_ns += grid[i + 1] - grid[i]
            longest_ns = max(longest_ns, gap_ns)
            rows.append(
                dict(
                    index=i,
                    previous_ns=grid[i],
                    current_ns=grid[i + 1],
                    translation_m=None,
                    rotation_deg=None,
                    correct=False,
                )
            )
            continue
        gap_ns = 0
        t = float(np.linalg.norm(translations[i]))
        r = float(np.rad2deg(np.linalg.norm(rotations[i])))
        good = t <= TRANSLATION_M and r <= ROTATION_DEG
        correct += int(good)
        rows.append(
            dict(
                index=i,
                previous_ns=grid[i],
                current_ns=grid[i + 1],
                translation_m=t,
                rotation_deg=r,
                correct=good,
            )
        )

    def distribution(key):
        values = [r[key] for r in rows if r[key] is not None]
        if not values:
            return dict(median=None, p95=None, maximum=None)
        return dict(
            median=float(np.median(values)),
            p95=float(np.percentile(values, 95)),
            maximum=max(values),
        )

    accepted = len(translations)
    wrong = accepted - correct
    return dict(
        all_intervals=total,
        accepted=accepted,
        wrong=wrong,
        correct=correct,
        missing=total - accepted,
        missing_reasons=dict(missing_reasons),
        correct_fraction=correct / total,
        accepted_fraction=accepted / total,
        accepted_wrong_fraction=wrong / accepted if accepted else None,
        longest_missing_s=longest_ns / 1e9,
        sustained_metric_coverage=accepted / total >= MIN_SUSTAINED_COVERAGE,
        translation_m=distribution("translation_m"),
        rotation_deg=distribution("rotation_deg"),
        per_interval=rows,
    )


def pair_gate(base, guided):
    if base["all_intervals"] != guided["all_intervals"]:
        raise ValueError("Different interval denominators")
    ba, ga = base["accepted"], guided["accepted"]
    # Exactly compare wrong fractions against the 5 percentage point cap.
    # An undefined denominator cannot satisfy the prespecified gain rule.
    constrained = (
        None
        if not ba or not ga
        else (100 * (guided["wrong"] * ba - base["wrong"] * ga) <= MAX_WRONG_INCREASE_PP * ba * ga)
    )
    improved = guided["correct"] > base["correct"]
    return dict(
        correct_share_higher=improved,
        accepted_wrong_share_within_cap=constrained,
        clear_gain=improved and constrained is True,
    )


def matched_pair(base, guided):
    for key in (
        "timestamps_ns",
        "camera_source_sha256",
        "calibration_sha256",
        "camera_to_imu",
        "window",
        "opencv",
    ):
        if key not in base or base[key] != guided.get(key):
            raise ValueError(f"Unmatched frozen input: {key}")
    if len(base["timestamps_ns"]) != GRID_INTERVALS + 1 or any(
        base["window"].get(k) != v for k, v in WINDOW.items()
    ):
        raise ValueError("Not the locked 30-second 4 Hz window")
    if "stereo_matching" in base or guided.get("stereo_matching") != GUIDED:
        raise ValueError("Expected the unrestricted and locked guided matcher")


def clock_sensitivity(clock, reference_sha, grid):
    matches = [
        c
        for c in clock.values()
        if c["source_sha256"][1] == reference_sha and c["window_ns"] == [grid[0], grid[-1]]
    ]
    if len(matches) != 1:
        raise ValueError("Missing or unmatched independent clock diagnostic")
    c = matches[0]
    # Clock fits are diagnostic only. Preserve unshifted primary scoring;
    # explore both signs at the optimum and the uncertainty bound if needed.
    best = abs(c["best_shift_ms"])
    bound = max(abs(x) for x in c["block_bootstrap_p025_p975_ms"])
    return sorted(
        {
            int(round(sign * amount * 1e6))
            for amount in (best, bound)
            if amount > 0.5
            for sign in (-1, 1)
        }
    )


def evaluate(pairs, clock):
    if len(pairs) != 2:
        raise ValueError("Require both predeclared sequences")
    results = []
    seen = []
    for base_path, guided_path, ref_path in pairs:
        files = [Path(p) for p in (base_path, guided_path, ref_path)]
        hashes = [identity(p) for p in files]
        base, guided = (json.loads(p.read_text()) for p in files[:2])
        matched_pair(base, guided)
        sources = base["camera_source_sha256"]
        if any(sources == old_sources or hashes[2] == old_ref for old_sources, old_ref in seen):
            raise ValueError("Both comparisons must use distinct source recordings")
        seen.append((sources, hashes[2]))
        times, reference = read_csv(files[2], POSE_HEADER)
        shifts = clock_sensitivity(clock, hashes[2], base["timestamps_ns"])
        b = quality(base, times, reference)
        g = quality(guided, times, reference)
        sensitivity = []
        for delta_ns in shifts:
            try:
                sb = quality(base, times + delta_ns, reference)
                sg = quality(guided, times + delta_ns, reference)
                sensitivity.append(
                    dict(
                        reference_timestamp_add_ns=delta_ns,
                        unrestricted={
                            k: sb[k] for k in ("correct", "accepted", "wrong", "all_intervals")
                        },
                        guided={
                            k: sg[k] for k in ("correct", "accepted", "wrong", "all_intervals")
                        },
                        gate=pair_gate(sb, sg),
                    )
                )
            except ValueError as exc:
                sensitivity.append(dict(reference_timestamp_add_ns=delta_ns, refused=str(exc)))
        if hashes != [identity(p) for p in files]:
            raise ValueError("Source changed during scoring")
        results.append(
            dict(
                source_sha256=dict(
                    zip(("unrestricted_estimate", "guided_estimate", "external_reference"), hashes)
                ),
                unrestricted=b,
                guided=g,
                gate=pair_gate(b, g),
                sensitivity=sensitivity,
            )
        )
    primary = all(p["gate"]["clear_gain"] for p in results)
    # Check all independent per-window sign choices, not just both plus/both minus.
    refused = any("refused" in x for p in results for x in p["sensitivity"])
    alternatives = [
        [p["gate"]["clear_gain"]]
        + [x["gate"]["clear_gain"] for x in p["sensitivity"] if "gate" in x]
        for p in results
    ]
    stable = not refused and all(all(v) == primary for v in product(*alternatives))
    return dict(
        schema_version=1,
        correct_translation_m=TRANSLATION_M,
        correct_rotation_deg=ROTATION_DEG,
        max_accepted_wrong_increase_percentage_points=MAX_WRONG_INCREASE_PP,
        minimum_sustained_metric_coverage=MIN_SUSTAINED_COVERAGE,
        pairs=results,
        primary_clear_gain=primary,
        clear_gain=primary and stable,
        verdict="clear_gain"
        if primary and stable
        else "no_clear_gain"
        if stable
        else "not_decided",
        caveat="All intervals count. Sparse coverage is not sustained metric drift; fused prediction errors are reported separately. No production default.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--pair",
        nargs=3,
        action="append",
        required=True,
        metavar=("UNRESTRICTED", "GUIDED", "REFERENCE"),
    )
    parser.add_argument("--clock-check", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    clock_sha = identity(args.clock_check)
    result = evaluate(args.pair, json.loads(args.clock_check.read_text()))
    if identity(args.clock_check) != clock_sha:
        raise ValueError("Clock diagnostic changed during scoring")
    result["clock_sha256"] = clock_sha
    with args.out.open("x", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, allow_nan=False)
        stream.write("\n")


if __name__ == "__main__":
    main()
