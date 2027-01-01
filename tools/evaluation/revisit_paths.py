"""Independent v3 Test A verdict from three explicitly pinned score reports (#239).

No estimation, reference access, or fitting. The original v2 sources were
ineligible and this research verdict must not override that safety result.
"""

import argparse
import json
import math
from pathlib import Path

from tools.evaluation.rgbd_dev_score import pinned_bytes

# Predeclared metadata identity, selected before images or pose values were opened.
SOURCES = {
    "office": (
        1341847980822978000,
        88,
        2329,
        "a73ccdef84a0a2283f3937753986677e534bd39d6290cbeb9c8f84525ed4ef5d",
        "e255d5d9c5bab915132c7ac5ec4e23f9f1efe98f765b0c9b26ac74e40b02533f",
    ),
    "textured": (
        1341840083926071000,
        57,
        695,
        "2a4e223e69366880d39563200a22c8a96894918d6065a4474bf89c48596b816f",
        "001345f9ed03d5a945cbaaeb688ce4214d66767c094d0cb139d290669ae0f431",
    ),
    "untextured": (
        1341840943154503000,
        38,
        165,
        "cef8d7bee80595c7c34cb1083c900bb8d182defa2da24e913e5272c911a2ff56",
        "f463c39800a81c96a7f9c08601308d6c5519c4de701f55acdf51a1a93a20221a",
    ),
}


def finite(value):
    return type(value) in (int, float) and math.isfinite(value)


def at_most(value, limit):
    return finite(value) and value <= limit


def inspect(name, report):
    """Report each gate, not a single obscuring average; missing values cannot pass."""
    first, key_count, pair_count, timing_digest, reference_sha = SOURCES[name]
    timing = report["timing_policy"]
    if (
        timing["protocol"] != "v3-a-tum-metadata"
        or timing["first_rgb_ns"] != first
        or timing["index_timestamps_sha256"] != timing_digest
        or timing["max_native_gap_ns"] != 110_000_000
        or report["reference_sha256"] != reference_sha
        or report["original_v2_source_eligibility"] != "ineligible_fixed_first_anchor"
    ):
        raise ValueError(f"{name}: score report is not from its audited v3 source")
    before, after = report["before"], report["after"]
    paths = (before["rows"], after["rows"])
    if (
        any(p["total"] != key_count or len(p["rows"]) != key_count for p in (before, after))
        or paths[0][0]["timestamp_ns"] != first
        or paths[1][0]["timestamp_ns"] != first
        or any(
            p["scored"]
            != sum(r["pose_present"] is True and r["reference_present"] is True for r in p["rows"])
            for p in (before, after)
        )
    ):
        raise ValueError(f"{name}: wrong path denominator or anchor")
    fields = ("timestamp_ns", "reference_present", "pose_present")
    unchanged = (
        all(all(a[k] == b[k] for k in fields) for a, b in zip(*paths, strict=True))
        and before["scored"] == after["scored"]
    )
    covered = sum(r["reference_present"] is True for r in paths[0])
    revisits = report["revisit_verdict"]
    total, lacking = revisits["eligible"], revisits["reference_unavailable"]
    accepted, applied = revisits["accepted"], revisits["applied"]
    if (
        type(total) is not int
        or total != pair_count
        or type(lacking) is not int
        or not 0 <= lacking <= total
        or len(revisits["rows"]) != total
        or len({(r["earlier"], r["later"]) for r in revisits["rows"]}) != total
        or any(not 0 <= r["earlier"] < r["later"] < key_count for r in revisits["rows"])
        or lacking != sum(r["true_return"] is None for r in revisits["rows"])
        or set(accepted) != {"correct", "imprecise", "false", "unscored"}
        or set(applied) != set(accepted)
        or any(
            counts[category]
            != sum(r[flag] is True and r["verdict"] == category for r in revisits["rows"])
            for counts, flag in ((accepted, "accepted"), (applied, "applied"))
            for category in counts
        )
        or any(type(v) is not int or v < 0 for v in (*accepted.values(), *applied.values()))
        or sum(accepted.values()) > total
        or any(applied[category] > accepted[category] for category in accepted)
    ):
        raise ValueError(f"{name}: invalid revisit denominator")
    # These are reference availability, distinct from effective anchored pose coverage.
    accepted_total = sum(accepted.values())
    no_false = accepted["false"] == 0
    accepted_truth_coverage = accepted["unscored"] * 10 <= accepted_total
    pieces = report["fixed_reference_arc_pieces"]
    complete = pieces["total"] > 0 and pieces["scored"] == pieces["total"]
    pos, angle = pieces["translation_m"], pieces["rotation_deg"]
    harm = report["absolute_harm"]
    absolute, endpoint = harm["position_m"], harm["endpoint"]
    checks = dict(
        no_false_accepted=no_false,
        reference_path_90_percent=covered * 10 >= key_count * 9,
        reference_pairs_90_percent=(total - lacking) * 10 >= total * 9,
        accepted_unscored_at_most_10_percent=accepted_truth_coverage,
        coverage_unchanged=unchanged,
        correct_applied=applied["correct"] > 0,
        rms_and_endpoint_improved=bool(
            absolute
            and endpoint
            and finite(absolute["rms"])
            and absolute["rms"] < 0
            and finite(endpoint["translation_m"])
            and endpoint["translation_m"] < 0
        ),
        absolute_no_harm=bool(
            absolute
            and endpoint
            and at_most(absolute["rms"], 0.02)
            and at_most(absolute["p95"], 0.05)
            and at_most(absolute["maximum"], 0.05)
            and at_most(endpoint["translation_m"], 0.05)
        ),
        complete_piece_metrics=complete,
        aggregate_piece_no_harm=at_most(pos["rms_harm"], 0.01) and at_most(angle["rms_harm"], 0.5),
    )
    # Real untextured stress can lose tracking or refuse; it must not accept a
    # false constraint, and an unscored accepted constraint cannot certify that.
    stress = name == "untextured"
    v3_pass = (
        no_false and accepted["unscored"] == 0 and unchanged if stress else all(checks.values())
    )
    return dict(
        stress=stress,
        checks=checks,
        reference_path_count=covered,
        path_targets=key_count,
        reference_pair_count=total - lacking,
        tested_pairs=total,
        accepted=accepted,
        applied=applied,
        estimated_coverage_before=before["scored"],
        estimated_coverage_after=after["scored"],
        v3_research_pass=v3_pass,
        v2_strict_piece_no_harm=complete
        and at_most(pos["max_piece_harm"], 0.01)
        and at_most(angle["max_piece_harm"], 0.5),
        original_v2_source_eligibility="ineligible_fixed_first_anchor",
        geometry_and_same_mark="unavailable_not_passed",
    )


def evaluate(reports):
    if set(reports) != set(SOURCES):
        raise ValueError("Both primary sequences and the stress sequence are required")
    results = {name: inspect(name, reports[name]) for name in SOURCES}
    return dict(
        sequences=results,
        research_pass=all(row["v3_research_pass"] for row in results.values()),
        automatic_application_authorized=False,
        original_v2_pass=False,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in SOURCES:
        parser.add_argument(name, type=Path)
        parser.add_argument(f"{name}_sha256")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    digests = {name: getattr(args, f"{name}_sha256") for name in SOURCES}
    reports = {
        name: json.loads(pinned_bytes(getattr(args, name), digest))
        for name, digest in digests.items()
    }
    result = evaluate(reports)
    result["score_sha256"] = digests
    with args.output.open("x", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, allow_nan=False)
        stream.write("\n")


if __name__ == "__main__":
    main()
