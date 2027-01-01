"""Fresh synthetic RGB-D cross-segment recognition development pilot (#239).

Two 61-frame native-rate clips with a forced timestamp gap, known generated
geometry but no reference in the estimator. All 25 cross-clip keyframe matches
are retained, including refusals. Geometry only, no selection, consensus,
identity assertion, relocalization or app integration. Old v3 sources untouched.
"""

import argparse
import hashlib
import json
from collections import Counter

from tools.evaluation import fixture
from tools.evaluation import revisit_native_render as render
from tools.reconstruction import revisit, rgbd_chain, rgbd_odometry, segment_chain

CASES = ("overlap", "unrelated", "twins")
KEYS = (0, 15, 30, 45, 60, 61, 76, 91, 106, 121)


def sources(case):
    if case not in CASES:
        raise ValueError("Unknown development scenario")
    layout = "twins-52001" if case == "twins" else "random-52000"
    second = "random-52002" if case == "unrelated" else layout
    first = list(render.schedule(layout))[:61]
    if case == "unrelated":
        later = list(render.schedule(second))[:61]
    else:
        shift = fixture.layout_definition(layout)["period_m"] if case == "twins" else 0.02
        later = [(t, (p[0] + shift, p[1], p[2]), yaw + 1, pitch) for t, p, yaw, pitch in first]
    return [(layout, first, 0), (second, later, 3_000_000_000)]


def generate(case):
    """Produce estimator inputs and separate synthetic reference poses."""
    import cv2
    import numpy as np

    rows, pictures, truth = [], {}, {}
    for layout, schedule, gap in sources(case):
        for t, position, yaw, pitch in schedule:
            rgb, depth = render.render_rgbd(position, yaw, pitch, layout=layout)
            t += gap
            pictures[t] = (cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY), depth)
            rows.append(dict(rgb_ns=t, status="paired"))
            truth[t] = np.asarray(fixture.pose(position, yaw, pitch)[1])
    return rows, pictures, truth


def predict(rows, pictures):
    """Inputs only. Preserve every proposed transform and local chain."""
    import cv2
    import numpy as np

    cv2.setNumThreads(1)
    cv2.setRNGSeed(0)
    cal, _ = rgbd_chain.calibration("synthetic-52000")

    def estimator(a, b):
        ga, da = pictures[a["rgb_ns"]]
        gb, db = pictures[b["rgb_ns"]]
        transform, _ = rgbd_odometry.adjacent_factor(ga, gb, da, db, cal)
        return transform

    chain = segment_chain.compose_segments(rows, estimator)
    fx, fy, cx, cy = cal["intrinsics_fx_fy_cx_cy"]
    k = np.array([[fx, 0, cx], [0, fy, cy], [0, 0, 1.0]])
    features = {}
    for i in KEYS:
        gray, depth = pictures[chain[i]["rgb_ns"]]
        features[i] = revisit.frame(gray, depth.astype(float) * cal["depth_unit_m"], k)
    proposals = []
    for a in KEYS[:5]:
        for b in KEYS[5:]:
            transform, info = revisit.match(features[a], features[b])
            proposals.append(
                dict(
                    a=a,
                    b=b,
                    reason=info.get("reason"),
                    inliers=info.get("inliers"),
                    relative=transform.tolist() if transform is not None else None,
                )
            )
    return dict(
        factors=dict(Counter(row["factor"] for row in chain)),
        segment_count=len(set(row["segment"] for row in chain)),
        keys={str(i): chain[i] for i in KEYS},
        proposals=proposals,
        applied=False,
    )


def score(prediction, truth, case):
    """No mutation of prediction; relative reference errors only for same scene."""
    import numpy as np

    scored = []
    for row in prediction["proposals"]:
        if row["relative"] is None:
            continue
        a, b = row["a"], row["b"]
        error = None
        if case != "unrelated":
            earlier = truth[prediction["keys"][str(a)]["rgb_ns"]]
            later = truth[prediction["keys"][str(b)]["rgb_ns"]]
            error = revisit.difference(np.linalg.inv(earlier) @ later, np.array(row["relative"]))
        scored.append(dict(a=a, b=b, inliers=row["inliers"], error_m_deg=error))
    return scored


def run(case):
    import cv2
    import numpy as np

    rows, pictures, truth = generate(case)
    prediction = predict(rows, pictures)
    digest = hashlib.sha256(
        json.dumps(prediction, sort_keys=True, allow_nan=False).encode()
    ).hexdigest()
    return dict(
        case=case,
        layouts=[source[0] for source in sources(case)],
        opencv=cv2.__version__,
        numpy=np.__version__,
        prediction_sha256=digest,
        prediction=prediction,
        scored=score(prediction, truth, case),
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("case", choices=CASES)
    print(json.dumps(run(parser.parse_args().case), indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
