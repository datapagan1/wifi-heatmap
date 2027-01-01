"""Fresh synthetic partial-map and oblique-view context stress (#239).

The ideal map and query-local poses are optimistic, not odometry. Compare
the identical query against both-room and only-left maps. The right query
room has no mapped keyframes in the partial map, even though its twin may
match or the common corridor may overlap. No selection, identity proof, relocalization or app integration.
"""

import argparse
import hashlib
import json

from tools.evaluation import fixture, segment_context
from tools.evaluation import revisit_native_render as render
from tools.reconstruction import revisit

SEEDS = (54000, 54001, 54002)


def source_views(seed):
    if seed not in SEEDS:
        raise ValueError("Only declared fresh development scenes")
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


def query_view(view, period):
    """Fixed oblique viewpoint perturbation, same in both map conditions."""
    phase, (pos, yaw, pitch) = view
    shifted = (pos[0] + period + 0.14, pos[1] + 0.03, pos[2] + 0.04)
    return phase, (shifted, yaw + 10, pitch + 3)


def map_sides(partial):
    return (0,) if partial else (0, 1)


def generate(seed, partial):
    """Render independent query and ideal map poses; return separate reference."""
    import cv2
    import numpy as np

    layout, period, poses = source_views(seed)
    rng = np.random.default_rng(seed)
    k = np.array([[320, 0, 319.5], [0, 320, 239.5], [0, 0, 1.0]])

    def make(view, query):
        phase, (pos, yaw, pitch) = view
        rgb, depth = render.render_rgbd(pos, yaw, pitch, layout=layout)
        gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
        if query:
            # Illustrative blur and independent noise, not calibrated phone noise.
            gray = cv2.GaussianBlur(gray, (3, 3), 0.6)
            gray = np.clip(gray.astype(float) + rng.normal(0, 3, gray.shape), 0, 255)
            gray = gray.astype(np.uint8)
            sigma_mm = 5 + 10 * (depth.astype(float) * 0.001) ** 2
            noisy = depth.astype(float) + rng.normal(0, 1, depth.shape) * sigma_mm
            depth = np.where(depth > 0, np.clip(noisy, 1, 65535), 0).astype(np.uint16)
        pose = np.asarray(fixture.pose(pos, yaw, pitch)[1])
        return phase, pose, revisit.frame(gray, depth * 0.001, k)

    anchor = []
    for side in map_sides(partial):
        for phase, (pos, yaw, pitch) in poses:
            moved = (pos[0] + side * period, pos[1], pos[2])
            anchor.append(make((phase, (moved, yaw, pitch)), False))
    world = [make(query_view(view, period), True) for view in poses]
    origin = world[0][1].copy()
    query = [(phase, np.linalg.inv(origin) @ pose, frame) for phase, pose, frame in world]
    alias = origin.copy()
    alias[0, 3] -= period
    return anchor, query, origin, alias


def run(seed, partial=False):
    import cv2
    import numpy as np

    cv2.setNumThreads(1)
    cv2.setRNGSeed(0)
    anchor, query, origin, alias = generate(seed, partial)
    prediction = segment_context.predict(anchor, query)
    digest = hashlib.sha256(
        json.dumps(prediction, sort_keys=True, allow_nan=False).encode()
    ).hexdigest()
    return dict(
        seed=seed,
        partial=partial,
        opencv=cv2.__version__,
        numpy=np.__version__,
        prediction_sha256=digest,
        prediction=prediction,
        scored=segment_context.score(prediction, origin, alias),
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, required=True, choices=SEEDS)
    parser.add_argument("--partial", action="store_true")
    args = parser.parse_args()
    print(json.dumps(run(args.seed, args.partial), indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
