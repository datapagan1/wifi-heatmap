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
    """pictures: (measured axial depth in metres, intrinsics) per camera-to-anchor pose or None."""
    if any((a is None) != (b is None) for a, b in zip(baseline, candidate, strict=True)):
        raise ValueError("Candidate coverage changed")
    anchor = rigid(world_anchor)

    def frames(poses):
        return [
            (depth, camera, anchor @ rigid(pose))
            for (depth, camera), pose in zip(pictures, poses, strict=True)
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
        passed=max(harm.values()) <= 0.05 and not newly_closed,
    )
