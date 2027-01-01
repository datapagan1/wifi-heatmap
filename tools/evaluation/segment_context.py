"""Fresh synthetic twin-room context diagnostic (#239).

Ideal mapped and independent query-local camera poses (not odometry). Actual
RGB-D feature matching with fixed entrance and corridor phase sets. All pairs
within each phase retained; this is optimistic context evidence, not general
retrieval, identity proof, relocalization or app integration. No v3 test changes.
"""

import argparse
import hashlib
import json

from tools.evaluation import fixture
from tools.evaluation import revisit_native_render as render
from tools.reconstruction import revisit

SEEDS = (53000, 53001, 53002)


def views(seed):
    if seed not in SEEDS:
        raise ValueError("Only declared development scenes")
    layout = f"twins-{seed}"
    definition = fixture.layout_definition(layout)
    entrance = fixture.frame_poses(definition, "walking-revisit")
    p = definition["route_xyz_m"][0]
    return (
        layout,
        definition["period_m"],
        [
            *[("initial", entrance[i]) for i in (0, 2, 4)],
            ("context", ((p[0], p[1], p[2]), 90, 0)),
            ("context", ((p[0] + 0.25, p[1], p[2]), 270, 0)),
            ("context", ((p[0] - 0.25, p[1], p[2]), 90, 5)),
        ],
    )


def generate(seed, noisy):
    """Produce ideal map/local pose inputs and separate scoring transforms."""
    import cv2
    import numpy as np

    layout, period, poses = views(seed)
    rng = np.random.default_rng(seed)
    k = np.array([[320, 0, 319.5], [0, 320, 239.5], [0, 0, 1.0]])

    def make(view, side, query):
        phase, (pos, yaw, pitch) = view
        pos = (pos[0] + side * period + (0.02 if query else 0), pos[1], pos[2])
        yaw += 1 if query else 0
        rgb, depth = render.render_rgbd(pos, yaw, pitch, layout=layout)
        gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
        if query and noisy:
            gray = np.clip(gray.astype(float) + rng.normal(0, 2, gray.shape), 0, 255).astype(
                np.uint8
            )
            depth = np.where(
                depth > 0, np.clip(depth.astype(float) + rng.normal(0, 5, depth.shape), 1, 65535), 0
            ).astype(np.uint16)
        pose = np.array(fixture.pose(pos, yaw, pitch)[1])
        return phase, pose, revisit.frame(gray, depth * 0.001, k)

    anchor = [make(view, side, False) for side in (0, 1) for view in poses]
    world = [make(view, 1, True) for view in poses]
    origin = world[0][1].copy()
    query = [(phase, np.linalg.inv(origin) @ pose, frame) for phase, pose, frame in world]
    alias = origin.copy()
    alias[0, 3] -= period
    return anchor, query, origin, alias


def predict(anchor, query):
    """No reference pose input. Retain every phase-constrained pair and refusal."""
    import numpy as np

    rows = []
    for j, (phase, local_pose, b) in enumerate(query):
        for i, (a_phase, a_pose, a) in enumerate(anchor):
            if a_phase != phase:
                continue
            relative, info = revisit.match(a, b)
            candidate = None if relative is None else a_pose @ relative @ np.linalg.inv(local_pose)
            rows.append(
                dict(
                    a=i,
                    b=j,
                    phase=phase,
                    inliers=info.get("inliers"),
                    reason=info.get("reason"),
                    candidate=None if candidate is None else candidate.tolist(),
                )
            )
    return {"rows": rows, "applied": False}


def score(prediction, origin, alias):
    """Descriptive labels on fabricated reference only; not a selection rule."""
    import numpy as np

    rows = []
    for row in prediction["rows"]:
        if row["candidate"] is None:
            continue
        candidate = np.asarray(row["candidate"])
        true_error = revisit.difference(origin, candidate)
        alias_error = revisit.difference(alias, candidate)
        true = true_error[0] < 0.15 and true_error[1] < 5
        twin = alias_error[0] < 0.15 and alias_error[1] < 5
        rows.append(
            dict(
                a=row["a"],
                b=row["b"],
                phase=row["phase"],
                true_error_m_deg=true_error,
                alias_error_m_deg=alias_error,
                label="correct" if true else "alias" if twin else "other",
            )
        )
    summary = {}
    for phase in ("initial", "context"):
        selected = [r for r in rows if r["phase"] == phase]
        summary[phase] = {
            label: {
                "pairs": sum(r["label"] == label for r in selected),
                "query_views": len({r["b"] for r in selected if r["label"] == label}),
            }
            for label in ("correct", "alias", "other")
        }
    return {"rows": rows, "summary": summary}


def run(seed, noisy=False):
    import cv2
    import numpy as np

    cv2.setNumThreads(1)
    cv2.setRNGSeed(0)
    anchor, query, origin, alias = generate(seed, noisy)
    prediction = predict(anchor, query)
    digest = hashlib.sha256(
        json.dumps(prediction, sort_keys=True, allow_nan=False).encode()
    ).hexdigest()
    return dict(
        seed=seed,
        noisy=noisy,
        opencv=cv2.__version__,
        numpy=np.__version__,
        prediction_sha256=digest,
        prediction=prediction,
        scored=score(prediction, origin, alias),
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, choices=SEEDS, required=True)
    parser.add_argument("--noisy", action="store_true")
    args = parser.parse_args()
    print(json.dumps(run(args.seed, args.noisy), indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
