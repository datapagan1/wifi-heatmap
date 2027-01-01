"""Fresh development-only multi-return schedules (#239).

The 1/2/4-return routes are prefixes of one itinerary. Each designated return
re-observes a different original waypoint on a separate traversal of the same
route. Designation is NOT verified overlap, nor independent evidence: later
truth-only eligibility must enumerate all actual overlaps, even unplanned ones.
Factor-count ablation is valid ONLY on the fixed four-return schedule
with nested subsets of the designated exact pairs. The forward repeat passes
re-observe many more views than the reverse pass; never compare recognizer
performance across these prefixes as if they supply 1/2/4 opportunities.
The prefixes instead compare different scan effort (walking the route again).
Schedule generation does not render images; the optional designated-pair audit
uses only fresh development truth depth. Neither changes v3 or permits a
held-out experiment.
"""

import argparse
import hashlib
import json
import math
from pathlib import Path

from tools.evaluation import fixture, homes

DEVELOPMENT_SEEDS = (55000, 55001, 55002)
RETURN_COUNTS = (1, 2, 4)
FPS = 30
SECOND = 1_000_000_000
MIN_SEPARATION_S = 20
YAW_OFFSET_DEG = 10


def turn_to(keys, yaw, pitch):
    """Turn in place with the original fixture's 30-degree/s yaw bound."""
    position, previous_yaw, previous_pitch = keys[-1]
    delta = (yaw - previous_yaw + 180) % 360 - 180
    count = math.ceil(max(abs(delta), abs(pitch - previous_pitch)) / 30)
    for i in range(1, count + 1):
        share = i / count
        keys.append(
            (
                position,
                (previous_yaw + delta * share) % 360,
                previous_pitch + (pitch - previous_pitch) * share,
            )
        )


def route(seed, returns):
    if (
        type(seed) is not int
        or seed not in DEVELOPMENT_SEEDS
        or type(returns) is not int
        or returns not in RETURN_COUNTS
    ):
        raise ValueError("Only declared fresh development seeds and 1/2/4 returns")
    definition = fixture.layout_definition(f"random-{seed}")
    waypoints = definition["route_xyz_m"]
    initial = fixture.frame_poses(definition, "walking")
    # Distinct waypoints from opposite ends and interior portions. Visit the
    # endpoint first in each direction and then interior views on later passes.
    anchors = (0, len(waypoints) - 1, 2, len(waypoints) - 3)
    if len(set(anchors)) != 4 or len({waypoints[i] for i in anchors}) != 4:
        raise ValueError("Route needs four distinct anchor waypoints")
    keys = list(initial)
    designated = []
    for traversal, index in enumerate(anchors[:returns], 1):
        target = waypoints[index]
        earlier = next(i for i, key in enumerate(initial) if key[0] == target)
        path = waypoints[::-1] if traversal % 2 else waypoints
        poses = fixture.frame_poses(dict(definition, route_xyz_m=path), "walking")
        if keys[-1][0] != poses[0][0]:
            raise ValueError("Disconnected route traversal")
        turn_to(keys, *poses[0][1:])
        for pose in poses[1:]:
            keys.append(pose)
            if pose[0] != target:
                continue
            # Re-observe the same anchor with a mild prescribed heading offset;
            # exact relative transform is not an identity observation.
            turn_to(keys, (initial[earlier][1] + YAW_OFFSET_DEG) % 360, initial[earlier][2])
            later = len(keys) - 1
            if later - earlier < MIN_SEPARATION_S or (
                designated and later - designated[-1]["later_key"] < MIN_SEPARATION_S
            ):
                raise ValueError("Designated return is not temporally separate")
            designated.append(
                dict(traversal=traversal, waypoint=index, earlier_key=earlier, later_key=later)
            )
            turn_to(keys, *pose[1:])
    if len(designated) != returns:
        raise ValueError("Missing or repeated designated return")
    return keys, designated


def native_schedule(keys):
    """Same nanosecond schedule as native fixture, without rendering."""
    for i, (a, b) in enumerate(zip(keys, keys[1:])):
        p, yaw, pitch = a
        q, next_yaw, next_pitch = b
        turn = (next_yaw - yaw + 180) % 360 - 180
        for j in range(FPS):
            t = j / FPS
            yield (
                SECOND + (i * FPS + j) * SECOND // FPS,
                tuple(x + (y - x) * t for x, y in zip(p, q)),
                (yaw + turn * t) % 360,
                pitch + (next_pitch - pitch) * t,
            )
    yield SECOND + (len(keys) - 1) * SECOND, *keys[-1]


def rough_repeat_keys(initial, keys):
    """Count later keys near any first-pass key in position and yaw only.

    At least 20s apart, distance <=0.30m and circular yaw delta <=15 degrees.
    Each later key counted once; not a depth overlap or independent return.
    """
    return sum(
        any(
            i - j >= MIN_SEPARATION_S
            and math.dist(a[0], b[0]) <= 0.30
            and abs((a[1] - b[1] + 180) % 360 - 180) <= 15
            for j, b in enumerate(initial)
        )
        for i, a in enumerate(keys[len(initial) :], len(initial))
    )


def record(seed, returns):
    keys, designated = route(seed, returns)
    initial = fixture.frame_poses(fixture.layout_definition(f"random-{seed}"), "walking")
    record = dict(
        schema_version=1,
        seed=seed,
        split="fresh_development_only",
        number_of_designated_returns=returns,
        designated=designated,
        fps=FPS,
        contains_truth_poses=True,
        first_pass_key_count=len(initial),
        rough_first_pass_repeat_key_count=rough_repeat_keys(initial, keys),
        rough_repeat_rule=dict(apart_s=MIN_SEPARATION_S, max_distance_m=0.30, max_yaw_deg=15),
        keys=keys,
        code_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        fixture_sha256=hashlib.sha256(Path(fixture.__file__).read_bytes()).hexdigest(),
        homes_sha256=hashlib.sha256(Path(homes.__file__).read_bytes()).hexdigest(),
        caveat="Truth-only route schedule. Repeat-key count is position/yaw only, not eligible pairs. Factor-count comparison only uses subsets on fixed 4-return capture, not recognizer comparisons across prefixes.",
    )
    return record


def audit_designated(seed, returns):
    """Measure only declared pairs with the pinned truth-only overlap rule.

    Does not enumerate all eligible pairs, classify episodes or pass labels to
    any estimator. Unqualified designated pairs are reported, never replaced.
    """
    import numpy as np

    from tools.evaluation import eligible, revisit_native_render

    keys, designated = route(seed, returns)
    k = fixture.intrinsics(640, 480)
    intrinsics = [[k["fx"], 0, k["cx"]], [0, k["fy"], k["cy"]], [0, 0, 1]]
    rows = []
    for pair in designated:
        a, b = [keys[pair[name]] for name in ("earlier_key", "later_key")]
        depths = [
            revisit_native_render.render_rgbd(*pose, layout=f"random-{seed}")[1].astype(float)
            / 1000
            for pose in (a, b)
        ]
        poses = [np.asarray(fixture.pose(*pose)[1]) for pose in (a, b)]
        overlap = eligible.overlap(*depths, np.linalg.inv(poses[0]) @ poses[1], intrinsics)
        rows.append(dict(pair, overlap=overlap, eligible=overlap >= eligible.OVERLAP))
    return dict(
        seed=seed,
        rows=rows,
        rule_sha256=hashlib.sha256(Path(eligible.__file__).read_bytes()).hexdigest(),
        renderer_sha256=hashlib.sha256(
            Path(revisit_native_render.__file__).read_bytes()
        ).hexdigest(),
        caveat="Designated pairs only, not a complete eligibility roster or independent factors.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, choices=DEVELOPMENT_SEEDS, required=True)
    parser.add_argument("--returns", type=int, choices=RETURN_COUNTS, required=True)
    parser.add_argument("--audit-designated", action="store_true")
    args = parser.parse_args()
    run = audit_designated if args.audit_designated else record
    print(json.dumps(run(args.seed, args.returns), sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
