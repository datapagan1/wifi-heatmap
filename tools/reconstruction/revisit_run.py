"""Run a hash-pinned numeric revisit graph; no image or reference access (#239)."""

import argparse
import json
from dataclasses import asdict
from pathlib import Path

from tools.reconstruction import revisit, revisit_graph, rgbd_chain, rgbd_export


def verified_input(directory, manifest_sha, proposals_file, proposals_sha):
    directory = Path(directory)
    manifest = json.loads(revisit.checked_bytes(directory / "manifest.json", manifest_sha))
    if manifest["schema_version"] != 1 or manifest["sequence"] != "freiburg1_room":
        raise ValueError("Expected development export format")
    calibration, digest = rgbd_chain.calibration(manifest["sequence"])
    if (manifest["calibration"], manifest["calibration_sha256"]) != (calibration, digest):
        raise ValueError("Unexpected calibration")
    native_sha = manifest["native_report_sha256"]
    native = json.loads(revisit.checked_bytes(directory / "native.json", native_sha))
    keys = manifest["keyframes"]
    revisit.check_chain(native, keys)

    proposals = json.loads(revisit.checked_bytes(proposals_file, proposals_sha))
    pictures = [
        {key: row[key] for key in ("target_ns", "rgb_ns", "depth_ns", "pose_refusal")}
        for row in keys
    ]
    source = proposals["source"]
    if (
        source["manifest_sha256"] != manifest_sha
        or source["native_report_sha256"] != native_sha
        or source["calibration_sha256"] != digest
        or source["pictures"] != pictures
        or proposals["limits"]["gap_ns"] != 20_000_000_000
    ):
        raise ValueError("Revisit provenance differs from export")
    times = rgbd_chain.timestamps(
        row["target_ns"] if row["rgb_ns"] is None else row["rgb_ns"] for row in keys
    )
    pairs = proposals["pairs"]
    expected = [
        (i, j) for j in range(len(times)) for i in range(j) if times[j] - times[i] >= 20_000_000_000
    ]
    if [(row["earlier"], row["later"]) for row in pairs] != expected:
        raise ValueError("Incomplete or reordered revisit pair denominator")
    poses = [row["camera_to_anchor"] for row in keys]
    groups = revisit_graph.representatives(
        pairs, {i for i, pose in enumerate(poses) if pose is not None}
    )
    if proposals["groups"] != len(groups):
        raise ValueError("Revisit group count differs")
    return dict(
        pictures=pictures,
        times=times,
        poses=poses,
        pairs=pairs,
        native_sha=native_sha,
        limits=proposals["limits"],
        recognition_source=source,
    )


def run(directory, manifest_sha, proposals_file, proposals_sha, settings_file, settings_sha):
    import numpy as np
    import scipy

    verified = verified_input(directory, manifest_sha, proposals_file, proposals_sha)
    scales = revisit_graph.Scales(**json.loads(revisit.checked_bytes(settings_file, settings_sha)))
    result = revisit_graph.solve_graph(
        verified["poses"], verified["times"], verified["pairs"], scales
    )
    return dict(
        schema_version=1,
        manifest_sha256=manifest_sha,
        native_report_sha256=verified["native_sha"],
        proposals_sha256=proposals_sha,
        settings_sha256=settings_sha,
        scales=asdict(scales),
        recognition_limits=verified["limits"],
        recognition_source=verified["recognition_source"],
        pictures=verified["pictures"],
        times_ns=list(verified["times"]),
        baseline=verified["poses"],
        result=result,
        numpy_version=np.__version__,
        scipy_version=scipy.__version__,
        implementation_sha256={
            Path(module.__file__).name: rgbd_export.digest(module.__file__)
            for module in (revisit, revisit_graph, rgbd_chain)
        }
        | {Path(__file__).name: rgbd_export.digest(__file__)},
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("export", type=Path)
    parser.add_argument("manifest_sha256")
    parser.add_argument("proposals", type=Path)
    parser.add_argument("proposals_sha256")
    parser.add_argument("settings", type=Path)
    parser.add_argument("settings_sha256")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    revision = rgbd_export.tools_revision(__file__, revisit.__file__, revisit_graph.__file__)
    result = run(
        args.export,
        args.manifest_sha256,
        args.proposals,
        args.proposals_sha256,
        args.settings,
        args.settings_sha256,
    )
    result["tools_commit"] = revision
    with args.output.open("x", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, allow_nan=False)
        stream.write("\n")


if __name__ == "__main__":
    main()
