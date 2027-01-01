"""Development-only factor-count ablation on fixed four-return routes (#239).

The graph receives the same injected-drift path at every factor count, and
nested exact relative observations (oracle, not recognizer output). The
existing innovation gate and weights remain unchanged; report refused as well
as applied factors. Depth is ideal at 1 Hz (not native-rate visual odometry or
sensor noise). No held-out or production verdict; deliberately optimistic
diagnostic isolating count, compared with unchanged and true-path ceilings.
"""

import argparse
import hashlib
import json
from dataclasses import asdict
from pathlib import Path

from tools.evaluation import (
    fixture,
    multi_return_routes,
    revisit_homes,
    revisit_native_render,
    revisit_walls,
    wall_faces,
)
from tools.reconstruction import revisit_graph

COUNTS = (0, 1, 2, 4)
DRIFT_SEEDS = (1000, 1001, 1002)
SECOND = 1_000_000_000


def digest(value):
    return hashlib.sha256(
        json.dumps(value, sort_keys=True, allow_nan=False, separators=(",", ":")).encode()
    ).hexdigest()


def exact_pairs(truth, designated):
    """Use exact relative transforms; inlier fields are contract placeholders."""
    import numpy as np

    return [
        dict(
            earlier=row["earlier_key"],
            later=row["later_key"],
            group=i,
            reason=None,
            inliers=1,
            median_inlier_error_px=0.0,
            later_in_earlier=(
                np.linalg.inv(truth[row["earlier_key"]]) @ truth[row["later_key"]]
            ).tolist(),
        )
        for i, row in enumerate(designated)
    ]


def relative_path(truth):
    import numpy as np

    inverse = np.linalg.inv(truth[0])
    return [np.eye(4).tolist(), *[(inverse @ p).tolist() for p in truth[1:]]]


def predict(truth, designated, seed, drift_seed):
    """Same original path and fixed nested oracle factors for all counts."""
    if (
        seed not in multi_return_routes.DEVELOPMENT_SEEDS
        or drift_seed not in DRIFT_SEEDS
        or len(designated) != 4
    ):
        raise ValueError("Expected fixed development drift and four designated returns")
    baseline = revisit_homes.drift(truth, [seed, drift_seed])
    times = [SECOND * (i + 1) for i in range(len(truth))]
    pairs = exact_pairs(truth, designated)
    runs = [
        dict(
            count=n,
            graph=revisit_graph.solve_graph(baseline, times, pairs[:n], revisit_homes.SCALES),
        )
        for n in COUNTS
    ]
    return dict(seed=seed, drift_seed=drift_seed, baseline=baseline, oracle_pairs=pairs, runs=runs)


def render_depth(seed, keys):
    """Only ideal depth at the exact one-second keys; no photos saved."""
    import numpy as np

    layout = f"random-{seed}"
    k = fixture.intrinsics(640, 480)
    pictures, source = [], hashlib.sha256()
    for pose in keys:
        _, depth = revisit_native_render.render_rgbd(*pose, layout=layout)
        source.update(np.asarray(depth, dtype="<u2").tobytes())
        pictures.append((depth.astype(np.float32) / 1000, k))
    return pictures, source.hexdigest()


def quality(definition, anchor, truth_path, pictures, baseline, candidate):
    import numpy as np

    layout = f"random-{definition['geometry_seed']}"
    comparison = revisit_walls.compare(
        definition["walls_xz_m"], definition["doors_xz_m"], pictures, baseline, candidate, anchor
    )
    faces = wall_faces.wall_faces(
        definition["walls_xz_m"], definition["outer_count"], fixture.thickness_for(layout, None)
    )
    reports = {
        name: wall_faces.face_report(faces, comparison[name]["walls_xz_m"])
        for name in ("before", "after")
    }
    truth = np.asarray(truth_path)
    position_error = np.asarray(candidate)[:, :3, 3] - truth[:, :3, 3]
    change = {}
    for metric in ("walls_found", "drawn_correct", "faces_found"):
        a, b = [reports[n][metric]["10cm"] for n in ("before", "after")]
        change[metric] = None if a is None or b is None else b - a
    return dict(
        face_scores=reports,
        change_at_10cm=change,
        new_closed_doors=comparison["newly_closed_doors"],
        path_rms_m=float(np.sqrt(np.mean(np.sum(position_error**2, axis=1)))),
        geometry_refusal=comparison["after"]["refusal"],
        unchanged=baseline == candidate,
    )


def evaluate(seed):
    import numpy as np
    import scipy

    keys, designated = multi_return_routes.route(seed, 4)
    definition = fixture.layout_definition(f"random-{seed}")
    truth = [np.asarray(fixture.pose(*pose)[1]) for pose in keys]
    truth_path = relative_path(truth)
    predictions = [predict(truth, designated, seed, d) for d in DRIFT_SEEDS]
    # Freeze all oracle graph outputs before any wall scoring.
    hashes = [digest(p) for p in predictions]
    pictures, source_sha = render_depth(seed, keys)
    rows = []
    for p, sha in zip(predictions, hashes, strict=True):
        if digest(p) != sha:
            raise ValueError("Oracle prediction changed")
        baseline = p["baseline"]
        scores = [
            dict(
                count=n["count"],
                graph_status=n["graph"]["status"],
                factors=n["graph"]["selected"],
                **quality(
                    definition, truth[0], truth_path, pictures, baseline, n["graph"]["poses"]
                ),
            )
            for n in p["runs"]
        ]
        rows.append(
            dict(
                prediction_sha256=sha,
                prediction=p,
                scores=scores,
                true_path_ceiling=quality(
                    definition, truth[0], truth_path, pictures, baseline, truth_path
                ),
            )
        )
    return dict(
        seed=seed,
        rows=rows,
        ordered_depth_sha256=source_sha,
        schedule_sha256=digest(multi_return_routes.record(seed, 4)),
        code_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        implementation_sha256={
            Path(m.__file__).name: hashlib.sha256(Path(m.__file__).read_bytes()).hexdigest()
            for m in (
                revisit_homes,
                revisit_graph,
                revisit_native_render,
                revisit_walls,
                wall_faces,
            )
        },
        scales=asdict(revisit_homes.SCALES),
        numpy_version=np.__version__,
        scipy_version=scipy.__version__,
        caveat="Ideal 1Hz depth, fixed old injected drift/noise weights, exact oracle observations; no acceptance or deployment.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--seed", type=int, choices=multi_return_routes.DEVELOPMENT_SEEDS, required=True
    )
    args = parser.parse_args()
    print(json.dumps(evaluate(args.seed), sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
