"""Fixed development-only perturbations of upright measured range for scale calibration.

Apply only to the original upright measurement input, not predicted depth, camera
pose, or reconstruction. Missing depth stays zero. These are sensitivity probes,
not a fitted ARCore noise model. See #239 for the predeclared experiment.
"""

import argparse
import hashlib
import json
import math
from pathlib import Path

from tools.evaluation import edge_scale, fixture, wall_faces

CASES = (
    "unchanged",
    "global_minus3",
    "global_plus3",
    "global_minus5",
    "global_plus5",
    "blocks5",
    "thin25",
    "thin5",
    "left30_far",
    "left30_near",
    "left60_far",
    "left60_near",
)
GLOBAL = {
    "global_minus3": 0.97,
    "global_plus3": 1.03,
    "global_minus5": 0.95,
    "global_plus5": 1.05,
}


def perturb(measured_m, case, *, home, frame):
    """Return a new depth image; same random subset for each paint at a given frame.

    Depth values must be finite and nonnegative. Input zeros are unknown. For
    coherent contamination select the leftmost floor(fraction*N) valid pixels,
    ordered by column then row, rather than a random independent sample.
    """
    import numpy as np

    if case not in CASES:
        raise ValueError(f"Unknown stress case: {case}")
    if type(home) is not int or type(frame) is not int or home < 0 or frame < 0:
        raise ValueError("Expected nonnegative integer home/frame")
    depth = np.array(measured_m, dtype=np.float64, copy=True)
    if depth.ndim != 2 or not np.isfinite(depth).all() or (depth < 0).any():
        raise ValueError("Expected finite nonnegative 2D depth")
    if case == "unchanged":
        return depth
    if case in GLOBAL:
        return depth * GLOBAL[case]
    if case == "blocks5":
        return depth * (1.05 if (frame // 4) % 2 == 0 else 0.95)

    valid = np.flatnonzero(depth)
    if case in ("thin25", "thin5"):
        fraction = 0.25 if case == "thin25" else 0.05
        order = np.random.default_rng([home, frame]).permutation(valid)
        depth.flat[order[math.floor(fraction * len(valid)) :]] = 0
    else:
        fraction = 0.30 if case.startswith("left30") else 0.60
        row, column = np.unravel_index(valid, depth.shape)
        subset = valid[np.lexsort((row, column))[: math.floor(fraction * len(valid))]]
        depth.flat[subset] += 0.30 if case.endswith("far") else -0.30
        depth[depth < 0] = 0
    return depth


# Full independently published #374 learned and upright measured array hashes.
LEARNED = {
    56000: (
        "6ee7c2d4aaca337970fef60f49632899b186c6829cd318e9ca616f58045c8a59",
        "4cd1905c6ac89b6260f4e7edf78d1a35df5bdfebed51a34c44601c63a2354dcc",
        "90643a67bcaf31abaf35d8b7db9645202ed693fa289e2d62e1d1763150eddb7e",
    ),
    56001: (
        "964ac5d5ce6ad56fbab90be510287d8a7708dd2a776b6d2b89ac6770326979d2",
        "64fbe85b83aacc81b9be6e8bb5772dd4c91340a44984b98602e9e6575ade5012",
        "cff6a1f4a10b2d4d0c0478e4e5e3747b11460d8dc5d48946185d4d77f0b89eb6",
    ),
    56002: (
        "0593b4d55a4db3654c54a389b268069383c53c541a61ac977089d2ae12a46f5c",
        "d00db7336f89d194d38a719426833a8b328a9f11ffc7351619b0c078e4eb7472",
        "7e5b23c250f6418c19aab927e4a2b0b92f498bebb33f36bc6650ed44d4b55c12",
    ),
}
UPRIGHT = {
    56000: "9978748756608da7dc5d2448c6f812dbff55e6cc5bdea5612d8b6bf0554a74a8",
    56001: "12bc61a98e14fa035a0adc6b888156a3d8664f6f4d2fd9030e6893e1d21c5c53",
    56002: "650d0def260f82ed957d7b0f9d911019a1b7a064c7c09ea391192eae9ee1b198",
}
SOURCE_CODE = "4db656043f4ed59e399a11079b794e1b32d90d146425e4628a640ed247ce1482"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def canonical(value):
    return json.loads(json.dumps(value, allow_nan=False, sort_keys=True))


def verified(home, paint, path, reference):
    """Refuse different identities/inputs and replay every original score before stress."""
    if home not in LEARNED or paint not in edge_scale.PAINTS:
        raise ValueError("Only predeclared used homes/paints")
    raw = Path(reference).read_bytes()
    record = json.loads(raw)
    if (record["seed"], record["paint"]) != (home, paint):
        raise ValueError("Reference identity differs")
    if digest(Path(edge_scale.__file__).read_bytes()) != SOURCE_CODE:
        raise ValueError("Scale source changed")
    if record["file_sha256"] != digest(Path(path).read_bytes()):
        raise ValueError("Reference archive differs")
    arrays = edge_scale.load(path)
    # Verify inputs before calling any score.
    actual = {
        name: dict(
            dtype=value.dtype.str, shape=list(value.shape), sha256=digest(value.tobytes(order="C"))
        )
        for name, value in arrays.items()
    }
    if actual != record["arrays"]:
        raise ValueError("Reference array metadata differs")
    if actual["learned"]["sha256"] != LEARNED[home][edge_scale.PAINTS.index(paint)]:
        raise ValueError("Not the published learned prediction")
    if actual["measured_upright_m"]["sha256"] != UPRIGHT[home]:
        raise ValueError("Not the published lossless upright measurement")
    replay = canonical(edge_scale.replay(home, path))
    if any(replay[k] != record[k] for k in ("arrays", "valid_pairs", "scores")):
        raise ValueError("Uncorrupted exact replay differs")
    return arrays, replay, digest(raw)


def calibration(depth, camera, points, source):
    import numpy as np

    ratios = edge_scale.ratios(depth, camera, points, source)
    size = edge_scale.size_from(depth, camera, points, source)
    spread = None
    if size is not None:
        q25, q75 = np.percentile(ratios, [25, 75])
        spread = float((q75 - q25) / size)
    return dict(valid_pairs=len(ratios), factor=size, relative_iqr=spread)


def outcome(home, score):
    """Report each reference face's recall separately; precision is against all faces."""
    layout = f"random-{home}"
    d = fixture.layout_definition(layout)
    faces = wall_faces.wall_faces(
        d["walls_xz_m"], d["outer_count"], fixture.thickness_for(layout, None)
    )
    drawn = score["walls"]["walls_xz_m"]
    rows = [
        dict(wall=w, face=f, recall=wall_faces.face_report([[face]], drawn)["faces_found"]["10cm"])
        for w, group in enumerate(faces)
        for f, face in enumerate(group)
    ]
    return dict(
        score=score,
        per_face=rows,
        empty=not drawn,
    )


def compare(result, baseline):
    a, b = result["score"], baseline["score"]
    f, g = a["faces"], b["faces"]
    return dict(
        face_recall_change=f["faces_found"]["10cm"] - g["faces_found"]["10cm"],
        precision_change=(f["drawn_correct"]["10cm"] or 0) - (g["drawn_correct"]["10cm"] or 0),
        new_closed_doors=[
            d for d in a["walls"]["closed_doors"] if d not in b["walls"]["closed_doors"]
        ],
        per_face_recall_change=[
            dict(wall=r["wall"], face=r["face"], change=r["recall"] - t["recall"])
            for r, t in zip(result["per_face"], baseline["per_face"], strict=True)
        ],
    )


def evaluate(home, paint, path, reference):
    import numpy as np

    arrays, replay, reference_sha = verified(home, paint, path, reference)
    cameras = [dict(zip(edge_scale.CAMERA, row, strict=True)) for row in arrays["cameras"].tolist()]
    source = dict(zip(edge_scale.CAMERA, arrays["source"].tolist(), strict=True))
    learned, poses = arrays["learned"], arrays["poses"]
    points = arrays["measured_upright_m"]
    full = outcome(home, replay["scores"]["path"])
    base = replay["scores"]["upright"]["factors"]
    results, matched = {}, {}
    for case in CASES:
        frames = []
        for i, (depth, camera, measured) in enumerate(zip(learned, cameras, points, strict=True)):
            corrupted = perturb(measured, case, home=home, frame=i)
            row = calibration(depth, camera, corrupted, source)
            factor = row["factor"]
            row["frame"] = i
            row["relative_factor_change"] = (
                factor / base[i] - 1 if factor is not None and base[i] is not None else None
            )
            frames.append(row)
        factors = [r["factor"] for r in frames]
        if case == "unchanged" and factors != base:
            raise ValueError("Clean factors differ from pinned replay")
        selected = tuple(f is not None for f in factors)
        if selected not in matched:
            same = [1.0 if keep else None for keep in selected]
            matched[selected] = outcome(home, edge_scale.score(home, learned, cameras, poses, same))
        current = outcome(home, edge_scale.score(home, learned, cameras, poses, factors))
        results[case] = dict(
            frames=frames,
            refused=sum(f is None for f in factors),
            spread_over_5pct=sum(
                r["relative_iqr"] is not None and r["relative_iqr"] > 0.05 for r in frames
            ),
            candidate=current,
            same_views_network=matched[selected],
            vs_all_network=compare(current, full),
            vs_same_views_network=compare(current, matched[selected]),
        )
    return dict(
        seed=home,
        paint=paint,
        source_array_hashes=replay["arrays"],
        source_archive_sha256=digest(Path(path).read_bytes()),
        reference_sha256=reference_sha,
        code_sha256=digest(Path(__file__).read_bytes()),
        scale_code_sha256=SOURCE_CODE,
        numpy_version=np.__version__,
        full_network=full,
        cases=results,
        caveat="Used synthetic homes; fixed ungated calibration, spread descriptive only; no phone noise model or promotion.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--home", required=True, type=int, choices=tuple(LEARNED))
    parser.add_argument("--paint", required=True, choices=edge_scale.PAINTS)
    parser.add_argument("--input", required=True, type=Path)
    parser.add_argument(
        "--reference", required=True, type=Path, help="Original #374 lossless report"
    )
    args = parser.parse_args()
    print(
        json.dumps(
            evaluate(args.home, args.paint, args.input, args.reference),
            sort_keys=True,
            allow_nan=False,
        )
    )


if __name__ == "__main__":
    main()
