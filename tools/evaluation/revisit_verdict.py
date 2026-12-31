"""Scoring only: revisit transforms and paired before/after trajectory checks (#239).

No optimizer, recognizer, ground-truth alignment or threshold selection. All reference
queries are supplied by the independent scorer with strict timestamp brackets.
"""

import math
from collections import Counter

from tools.evaluation.rgbd_dev_score import errors
from tools.reconstruction.rgbd_chain import timestamps
from tools.reconstruction.stereo_vo import rigid


def verdict(translation_m, rotation_deg):
    """Signed protocol categories, independent of geometric opportunity labels."""
    if not all(
        x is not None and math.isfinite(x) and x >= 0 for x in (translation_m, rotation_deg)
    ):
        return "unscored"
    if translation_m > 0.20 or rotation_deg > 10:
        return "false"
    if translation_m > 0.05 or rotation_deg > 2:
        return "imprecise"
    return "correct"


def reference_pose(at, t):
    """Treat unavailable or invalid reference matrices as missing evidence."""
    if t is None:
        return None
    pose = at(t)
    if pose is None:
        return None
    try:
        return rigid(pose)
    except (ValueError, TypeError):
        return None


def score_revisits(keyframes, proposals, at, selected=None):
    """Every eligible proposal row stays in denominator; score accepted and applied separately.

    selected is None if graph has not run. Otherwise selected contains one row per
    candidate evidence group with explicit applied bool, as written by the graph.
    """
    import numpy as np

    cuts = timestamps(
        row["target_ns"] if row["rgb_ns"] is None else row["rgb_ns"] for row in keyframes
    )
    expected = [
        (i, j) for j in range(len(cuts)) for i in range(j) if cuts[j] - cuts[i] >= 20_000_000_000
    ]
    if [(p["earlier"], p["later"]) for p in proposals] != expected:
        raise ValueError("Incomplete or reordered eligible revisit denominator")
    accepted = {(p["earlier"], p["later"]): p for p in proposals if p["reason"] is None}
    applied = None if selected is None else set()
    groups = set()
    if selected is not None:
        for row in selected:
            pair = row["earlier"], row["later"]
            group = row["group"]
            if (
                pair not in accepted
                or group != accepted[pair]["group"]
                or group in groups
                or type(row["applied"]) is not bool
            ):
                raise ValueError("Graph selection inconsistent with correlated proposals")
            groups.add(group)
            if row["applied"]:
                applied.add(pair)
    # A graph group may not be omitted silently: even an inactive group is logged.
    if selected is not None and groups != {r["group"] for r in accepted.values()}:
        raise ValueError("Graph selection omits a correlation group")
    results = []
    for i, j in expected:
        a, b = keyframes[i], keyframes[j]
        row = dict(
            earlier=i,
            later=j,
            accepted=(i, j) in accepted,
            applied=None if applied is None else (i, j) in applied,
            true_return=None,
            translation_m=None,
            rotation_deg=None,
            verdict=None,
        )
        results.append(row)
        t0, t1 = a["rgb_ns"], b["rgb_ns"]
        truth = None
        ref0, ref1 = reference_pose(at, t0), reference_pose(at, t1)
        if ref0 is not None and ref1 is not None:
            truth = np.linalg.inv(ref0) @ ref1
            distance, angle = errors(np.eye(4), truth)
            if verdict(distance, angle) != "unscored":
                row["true_return"] = distance <= 1 and angle <= 30
            else:
                truth = None
        if not row["accepted"]:
            continue
        if truth is not None:
            x, y = errors(rigid(accepted[i, j]["later_in_earlier"]), truth)
            if verdict(x, y) != "unscored":
                row.update(translation_m=x, rotation_deg=y)
        row["verdict"] = verdict(row["translation_m"], row["rotation_deg"])

    def counts(rows):
        c = Counter(row["verdict"] for row in rows)
        return {key: c[key] for key in ("correct", "imprecise", "false", "unscored")}

    return dict(
        eligible=len(results),
        opportunity_count=sum(r["true_return"] is True for r in results),
        reference_unavailable=sum(r["true_return"] is None for r in results),
        accepted=counts([r for r in results if r["accepted"]]),
        applied=None if applied is None else counts([r for r in results if r["applied"]]),
        rows=results,
    )


def reference_pieces(native_times, keyframes, at, span_m=2.0):
    """Fix intervals solely from native reference arc and scheduled key timestamps.

    First key in each continuous reference segment starts a piece. The first
    subsequent key at/above span_m closes it. Missing pose never affects cut
    selection. Missing reference splits arc; incomplete tails are not 2m pieces.
    """
    import numpy as np

    if not math.isfinite(span_m) or span_m <= 0:
        raise ValueError("Invalid reference span")
    arc, segment = {}, 0
    prev, distance = None, 0.0
    for t in timestamps(native_times):
        truth = reference_pose(at, t)
        if truth is None:
            if prev is not None:
                segment += 1
            prev, distance = None, 0.0
            continue
        if prev is not None:
            distance += float(np.linalg.norm(truth[:3, 3] - prev[:3, 3]))
        arc[t] = segment, distance
        prev = truth
    pieces, start = [], None
    for i, row in enumerate(keyframes):
        t = row["rgb_ns"]
        if t is None:
            # A missing scheduled image does not erase the observed reference arc.
            continue
        if t not in arc:
            start = None
            continue
        segment, distance = arc[t]
        if start is None or start[1] != segment:
            start = (i, segment, distance)
            continue
        span = distance - start[2]
        if span >= span_m:
            pieces.append(dict(first=start[0], last=i, reference_arc_m=span))
            start = (i, segment, distance)
    return pieces


def paired_relative_checks(keyframes, baseline, candidate, at, pairs):
    """Score identical key endpoints before and after without supplying missing poses."""
    import numpy as np

    if not len(keyframes) == len(baseline) == len(candidate):
        raise ValueError("Candidate timeline changed")
    if any((a is None) != (b is None) for a, b in zip(baseline, candidate)):
        raise ValueError("Candidate coverage changed")
    if baseline[0] is not None and not np.array_equal(baseline[0], candidate[0]):
        raise ValueError("Candidate anchor changed")
    results = []
    for pair in pairs:
        i, j = pair["first"], pair["last"]
        if not 0 <= i < j < len(keyframes):
            raise ValueError("Invalid fixed interval")
        row = dict(
            pair,
            before_translation_m=None,
            before_rotation_deg=None,
            after_translation_m=None,
            after_rotation_deg=None,
            translation_harm_m=None,
            rotation_harm_deg=None,
            same_mark_error_before_m=None,
            same_mark_error_after_m=None,
            same_mark_harm_m=None,
        )
        results.append(row)
        ti, tj = keyframes[i]["rgb_ns"], keyframes[j]["rgb_ns"]
        if baseline[i] is None or baseline[j] is None or ti is None or tj is None:
            continue
        a, b = reference_pose(at, ti), reference_pose(at, tj)
        if a is None or b is None:
            continue
        truth = np.linalg.inv(a) @ b
        before = np.linalg.inv(rigid(baseline[i])) @ rigid(baseline[j])
        after = np.linalg.inv(rigid(candidate[i])) @ rigid(candidate[j])
        x, y = errors(before, truth)
        u, v = errors(after, truth)
        if verdict(x, y) == "unscored" or verdict(u, v) == "unscored":
            continue
        row.update(
            before_translation_m=x,
            before_rotation_deg=y,
            after_translation_m=u,
            after_rotation_deg=v,
            translation_harm_m=u - x,
            rotation_harm_deg=v - y,
        )
        if pair.get("same_mark", False):
            distance = np.linalg.norm(truth[:3, 3])
            if distance > 0.05:
                raise ValueError("Same-mark reference endpoints exceed 5 cm")
            old_error = float(abs(np.linalg.norm(before[:3, 3]) - distance))
            new_error = float(abs(np.linalg.norm(after[:3, 3]) - distance))
            row.update(
                same_mark_error_before_m=old_error,
                same_mark_error_after_m=new_error,
                same_mark_harm_m=new_error - old_error,
            )
    scored = [r for r in results if r["before_translation_m"] is not None]

    def summary(unit):
        before = [r[f"before_{unit}"] for r in scored]
        after = [r[f"after_{unit}"] for r in scored]
        if not before:
            return dict(rms_before=None, rms_after=None, rms_harm=None, max_piece_harm=None)
        a, b = (
            math.sqrt(sum(x * x for x in before) / len(before)),
            math.sqrt(sum(x * x for x in after) / len(after)),
        )
        return dict(
            rms_before=a,
            rms_after=b,
            rms_harm=b - a,
            max_piece_harm=max(y - x for x, y in zip(before, after, strict=True)),
        )

    return dict(
        total=len(results),
        scored=len(scored),
        translation_m=summary("translation_m"),
        rotation_deg=summary("rotation_deg"),
        rows=results,
    )
