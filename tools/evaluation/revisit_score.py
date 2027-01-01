"""Independently score a locked RGB-D graph result; never optimize it (#239)."""

import argparse
import json
from dataclasses import asdict
from pathlib import Path

from tools.evaluation import revisit_verdict as verdict
from tools.evaluation import rgbd_dev_score as score
from tools.reconstruction import revisit, revisit_graph, revisit_run, rgbd_export
from tools.reconstruction.stereo_vo import rigid


def verify_candidate(verified, graph, manifest_sha, proposals_sha, settings, settings_sha):
    import numpy as np

    expected = dict(
        schema_version=1,
        manifest_sha256=manifest_sha,
        native_report_sha256=verified["native_sha"],
        proposals_sha256=proposals_sha,
        settings_sha256=settings_sha,
        scales=asdict(settings),
        recognition_limits=verified["limits"],
        recognition_source=verified["recognition_source"],
        pictures=verified["pictures"],
        times_ns=list(verified["times"]),
        baseline=verified["poses"],
    )
    if any(graph.get(k) != v for k, v in expected.items()):
        raise ValueError("Graph provenance, settings or baseline differ")
    baseline = expected["baseline"]
    result = graph["result"]
    candidate = result["poses"]
    if len(baseline) != len(candidate) or any(
        (a is None) != (b is None) for a, b in zip(baseline, candidate)
    ):
        raise ValueError("Candidate timeline or coverage changed")
    for p in candidate:
        if p is not None:
            rigid(p)  # all output poses finite and proper
    if baseline[0] is not None and not np.array_equal(baseline[0], candidate[0]):
        raise ValueError("Candidate anchor changed")

    representatives = revisit_graph.representatives(
        verified["pairs"], {i for i, p in enumerate(baseline) if p is not None}
    )
    selection = result["selected"]
    if [(r["group"], r["earlier"], r["later"]) for r in selection] != [
        (r["group"], r["earlier"], r["later"]) for r in representatives
    ] or any(type(r["applied"]) is not bool for r in selection):
        raise ValueError("Graph selection differs from deterministic representatives")
    status = result["status"]
    if status == "candidate":
        if not any(r["applied"] for r in selection):
            raise ValueError("Candidate has no applied group")
    elif status in ("no_accepted_group", "all_innovations_refused", "solver_refused"):
        if any(r["applied"] for r in selection) or baseline != candidate:
            raise ValueError("Refused graph changed the original trajectory")
    else:
        raise ValueError("Unknown graph status")
    return candidate, selection


def evaluate(native_times, keyframes, baseline, candidate, proposals, selection, at):
    import numpy as np

    if baseline[0] is None or not np.array_equal(rigid(baseline[0]), np.eye(4)):
        raise ValueError("Missing or shifted first anchor")
    reference = at(native_times[0])
    if reference is None:
        raise ValueError("Missing reference at first native anchor")
    anchor = np.linalg.inv(rigid(reference))
    pieces = verdict.reference_pieces(native_times, keyframes, at)
    # This also independently validates unchanged coverage and the fixed anchor.
    relative = verdict.paired_relative_checks(keyframes, baseline, candidate, at, pieces)
    before = score.score_rows(
        [dict(r, camera_to_anchor=p) for r, p in zip(keyframes, baseline, strict=True)], at, anchor
    )
    after = score.score_rows(
        [dict(r, camera_to_anchor=p) for r, p in zip(keyframes, candidate, strict=True)], at, anchor
    )

    def delta(quantity):
        a, b = before[quantity], after[quantity]
        return {k: b[k] - a[k] for k in ("rms", "p95", "maximum")} if a and b else None

    endpoints = None
    if before["endpoint"] is not None and after["endpoint"] is not None:
        endpoints = {
            k: after["endpoint"][k] - before["endpoint"][k]
            for k in ("translation_m", "rotation_deg")
        }
    movement = [
        score.errors(rigid(a), rigid(b))
        for a, b in zip(baseline, candidate, strict=True)
        if a is not None
    ]
    return dict(
        before=before,
        after=after,
        absolute_harm=dict(
            position_m=delta("position"), rotation_deg=delta("rotation"), endpoint=endpoints
        ),
        fixed_reference_arc_pieces=relative,
        revisit_verdict=verdict.score_revisits(keyframes, proposals, at, selection),
        max_pose_change=dict(
            translation_m=max((x for x, _ in movement), default=None),
            rotation_deg=max((y for _, y in movement), default=None),
        ),
        same_mark=None,  # no explicit real mark in this public sequence
        geometry_score=None,  # graph poses alone do not measure walls/doors
    )


def score_locked(args, revision, manifest_sha, native_sha, reference_sha):
    verified = revisit_run.verified_input(
        args.export, manifest_sha, args.proposals, args.proposals_sha256
    )
    if verified["native_sha"] != native_sha:
        raise ValueError("Native digest differs from explicit score lock")
    settings = revisit_graph.Scales(
        **json.loads(revisit.checked_bytes(args.settings, args.settings_sha256))
    )
    graph = json.loads(revisit.checked_bytes(args.graph, args.graph_sha256))
    candidate, selection = verify_candidate(
        verified, graph, manifest_sha, args.proposals_sha256, settings, args.settings_sha256
    )
    manifest = json.loads(score.pinned_bytes(args.export / "manifest.json", manifest_sha))
    native = json.loads(score.pinned_bytes(args.export / "native.json", native_sha))
    # Reference only accessed AFTER graph identity, coverage, settings and selection verified.
    times, poses = score.reference_rows(score.pinned_bytes(args.reference, reference_sha))
    native_times = [r["rgb_ns"] for r in native]
    cache = {t: score.reference_at(times, poses, t) for t in native_times}
    result = evaluate(
        native_times,
        manifest["keyframes"],
        verified["poses"],
        candidate,
        verified["pairs"],
        selection,
        cache.get,
    )
    result.update(
        manifest_sha256=manifest_sha,
        native_sha256=native_sha,
        proposals_sha256=args.proposals_sha256,
        graph_sha256=args.graph_sha256,
        settings_sha256=args.settings_sha256,
        reference_sha256=reference_sha,
        tools_commit=revision,
        implementation_sha256=rgbd_export.digest(__file__),
        graph_status=graph["result"]["status"],
        graph_tools_commit=graph["tools_commit"],
    )
    if "timing_policy" in manifest:
        policy = manifest["timing_policy"]
        result["timing_policy"] = {
            k: v for k, v in policy.items() if k not in ("rgb_ns", "depth_ns")
        }
        result["original_v2_source_eligibility"] = "ineligible_fixed_first_anchor"
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("export", type=Path)
    parser.add_argument("proposals", type=Path)
    parser.add_argument("proposals_sha256")
    parser.add_argument("settings", type=Path)
    parser.add_argument("settings_sha256")
    parser.add_argument("graph", type=Path)
    parser.add_argument("graph_sha256")
    parser.add_argument("reference", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--manifest-sha256")
    parser.add_argument("--native-sha256")
    parser.add_argument("--reference-sha256")
    args = parser.parse_args()
    explicit = (args.manifest_sha256, args.native_sha256, args.reference_sha256)
    if any(v is not None for v in explicit) and not all(v is not None for v in explicit):
        parser.error(
            "Provide all three explicit score digests or none for the FR1 development lock"
        )
    manifest_sha, native_sha, reference_sha = (
        explicit
        if all(v is not None for v in explicit)
        else (score.MANIFEST_SHA, score.NATIVE_SHA, score.REFERENCE_SHA)
    )
    revision = rgbd_export.tools_revision(
        __file__,
        revisit_graph.__file__,
        revisit_run.__file__,
        revisit.__file__,
        score.__file__,
        verdict.__file__,
    )
    result = score_locked(args, revision, manifest_sha, native_sha, reference_sha)
    with args.output.open("x", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, allow_nan=False)
        stream.write("\n")


if __name__ == "__main__":
    main()
