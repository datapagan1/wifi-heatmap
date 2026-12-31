"""Compare walls and doorways from one walk before and after a path correction (#239).

Same measured depth, wall step and pictures for both paths. The true first pose only
places them in the plan; nothing else is aligned. Never use this to choose a path.
"""

from tools.evaluation.plan_score import plan_report
from tools.reconstruction.observed_walls import TOO_FAR, observed_walls
from tools.reconstruction.stereo_vo import rigid

STEP = 2  # every second pixel


def _score(walls, doors, frames, floor_y):
    try:
        found, refusal = observed_walls(frames, floor_y, STEP), None
    except ValueError as error:
        if str(error) != TOO_FAR:  # broken input is no result
            raise
        found, refusal = [], TOO_FAR
    report = plan_report(walls, doors, [], found, [])
    return dict(
        precision=report["wall_precision"]["fraction"] or 0.0,
        recall=report["wall_recall"]["fraction"] or 0.0,
        closed_doors=[
            row["door"]
            for row in report["opening_obstruction"]
            if row["any_crossing"] or row["interior_covered_fraction"] > 0.5
        ],
        refusal=refusal,
        walls_xz_m=found,
    )


def compare(walls, doors, pictures, baseline, candidate, world_anchor, floor_y=0.0):
    """pictures: (measured axial depth in metres, intrinsics), None only where the pose is None.

    Both paths are camera-to-first-camera, so they must start at exactly the identity.
    harm_passed says only that nothing got worse than allowed, not that the walls are good.
    """
    import numpy as np

    if not (len(pictures) == len(baseline) == len(candidate)):
        raise ValueError("Expected one picture and two poses per time")
    if any((a is None) != (b is None) for a, b in zip(baseline, candidate)):
        raise ValueError("Candidate coverage changed")
    if any(
        not path or path[0] is None or not np.array_equal(path[0], np.eye(4))
        for path in (baseline, candidate)
    ):
        raise ValueError("Missing or moved first anchor")
    if any(picture is None and pose is not None for picture, pose in zip(pictures, baseline)):
        raise ValueError("Missing picture for a known pose")
    anchor = rigid(world_anchor)

    def frames(poses):
        return [
            (*picture, anchor @ rigid(pose))
            for picture, pose in zip(pictures, poses)
            if pose is not None
        ]

    before, after = (_score(walls, doors, frames(p), floor_y) for p in (baseline, candidate))
    harm = {k: before[k] - after[k] for k in ("precision", "recall")}
    newly_closed = [door for door in after["closed_doors"] if door not in before["closed_doors"]]
    return dict(
        pictures=len(pictures),
        used=sum(p is not None for p in baseline),
        before=before,
        after=after,
        harm=harm,
        newly_closed_doors=newly_closed,
        harm_passed=max(harm.values()) <= 0.05 and not newly_closed,
    )
