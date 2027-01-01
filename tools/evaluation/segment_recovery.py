"""Development-only rigid alignment of independently tracked segments (#239).

Inputs are candidate inter-camera transforms from an imagined recognizer and
segment-local camera poses. No global trajectory or reference is passed to the
fit. This isolates geometric consensus, NOT place recognition or identity
verification. Even a consistent candidate can be a coherent look-alike: do not
apply it to the app or bridge missing frames. No existing held-out data used.
"""

import argparse
import json
from dataclasses import dataclass

from tools.reconstruction.stereo_vo import rigid


@dataclass(frozen=True)
class Evidence:
    anchor_id: int
    local_id: int
    group: int
    anchor_camera: object
    local_camera: object
    local_in_anchor_camera: object

    def transform(self):
        import numpy as np

        return (
            rigid(self.anchor_camera)
            @ rigid(self.local_in_anchor_camera)
            @ np.linalg.inv(rigid(self.local_camera))
        )


@dataclass(frozen=True)
class Limits:
    # Illustrative development thresholds, not validated acceptance settings.
    translation_m: float = 0.12
    rotation_deg: float = 4.0
    fit_groups: int = 3
    validation_groups: int = 2


def distances(reference, transforms):
    import numpy as np
    from scipy.spatial.transform import Rotation

    delta = np.linalg.inv(reference) @ transforms
    return np.linalg.norm(delta[:, :3, 3], axis=1), Rotation.from_matrix(
        delta[:, :3, :3]
    ).magnitude() * 180 / np.pi


def mean_transform(transforms):
    import numpy as np
    from scipy.spatial.transform import Rotation

    result = np.eye(4)
    result[:3, :3] = Rotation.from_matrix(transforms[:, :3, :3]).mean().as_matrix()
    result[:3, 3] = transforms[:, :3, 3].mean(axis=0)
    return result


def support(candidate, transforms, limits):
    t, r = distances(candidate, transforms)
    return (t <= limits.translation_m) & (r <= limits.rotation_deg)


def consistent_candidates(fit, validation, limits=Limits()):
    """Propose a transform only, never modify segment poses or fill gaps.

    Fit and validation must use independent correlation groups and disjoint,
    non-adjacent camera keys on both sides. A geometry-only candidate does not
    establish identity, even with multiple supporting groups.
    """
    import numpy as np

    if not (
        np.isfinite(limits.translation_m)
        and limits.translation_m > 0
        and np.isfinite(limits.rotation_deg)
        and 0 < limits.rotation_deg < 180
        and limits.fit_groups >= 3
        and limits.validation_groups >= 2
    ):
        raise ValueError("Invalid development limits")
    fit, validation = list(fit), list(validation)
    combined = fit + validation
    for field in ("anchor_id", "local_id", "group"):
        keys = [getattr(row, field) for row in combined]
        if any(type(x) is not int or x < 0 for x in keys) or len(set(keys)) != len(keys):
            raise ValueError("Evidence groups and camera keys must be independent")
        if field != "group" and any(b - a <= 1 for a, b in zip(sorted(keys), sorted(keys)[1:])):
            raise ValueError("Adjacent camera keys are correlated")
    left = np.array([row.transform() for row in fit]).reshape(-1, 4, 4)
    right = np.array([row.transform() for row in validation]).reshape(-1, 4, 4)
    result = {
        "status": "insufficient_evidence",
        "fit_count": len(left),
        "validation_count": len(right),
        "applied": False,
    }
    if len(left) < limits.fit_groups or len(right) < limits.validation_groups:
        return result
    hypotheses = {}
    for seed in left:
        selected = support(seed, left, limits)
        if selected.sum() < limits.fit_groups:
            continue
        candidate = mean_transform(left[selected])
        selected = support(candidate, left, limits)
        if selected.sum() < limits.fit_groups:
            continue
        # Refit only the fitting set. Validation cannot alter the transform.
        candidate = mean_transform(left[selected])
        selected = support(candidate, left, limits)
        verified = support(candidate, right, limits)
        if selected.sum() < limits.fit_groups or verified.sum() < limits.validation_groups:
            continue
        key = tuple(np.flatnonzero(selected).tolist())
        hypotheses[key] = (candidate, selected, verified)
    if not hypotheses:
        return result | {"status": "no_consensus"}
    # Deterministic highest support, then fixed fit-key order.
    ranked = sorted(hypotheses.items(), key=lambda item: (-int(item[1][1].sum()), item[0]))
    _, (candidate, selected, verified) = ranked[0]
    alternatives = np.array([entry[1][0] for entry in ranked])
    if not np.all(support(candidate, alternatives, limits)):
        return result | {"status": "ambiguous_consensus", "hypothesis_count": len(ranked)}
    t, r = distances(candidate, right[verified])
    return result | {
        "status": "geometry_candidate_only",
        "anchor_from_local": candidate.tolist(),
        "fit_groups": [fit[i].group for i in np.flatnonzero(selected)],
        "validation_groups": [validation[i].group for i in np.flatnonzero(verified)],
        "validation_translation_rms_m": float(np.sqrt(np.mean(t**2))),
        "validation_rotation_rms_deg": float(np.sqrt(np.mean(r**2))),
    }


def simulate(seed, case):
    """Fabricated segment-local poses and noisy relative transform proposals."""
    import numpy as np

    from tools.reconstruction.revisit_graph import exp_se3

    rng = np.random.default_rng(seed)
    truth = exp_se3([1.2, -0.3, 0.7, 0.1, -0.35, 0.08])
    alias = truth @ exp_se3([2.0, 0.0, -0.1, 0.0, 0.5, 0.0])
    rows = []
    for i in range(16):
        anchor = exp_se3(rng.normal(0, [0.8, 0.3, 0.8, 0.1, 0.2, 0.1]))
        local = exp_se3(rng.normal(0, [0.8, 0.3, 0.8, 0.1, 0.2, 0.1]))
        if case == "overlap":
            link = truth if i % 4 != 3 else None
        elif case == "ambiguous_twins":
            link = truth if i % 2 == 0 else alias
        elif case == "coherent_alias":
            link = alias
        elif case == "no_overlap":
            link = None
        else:
            raise ValueError("Unknown case")
        if link is None:
            link = exp_se3(rng.normal(0, [3, 3, 3, 0.5, 0.5, 0.5]))
        noisy = link @ exp_se3(rng.normal(0, [0.025] * 3 + [0.01] * 3))
        relative = np.linalg.inv(anchor) @ noisy @ local
        rows.append(Evidence(i * 3, i * 3 + 50, i, anchor, local, relative))
    report = consistent_candidates(rows[:8], rows[8:])
    # Independent synthetic truth used only here, after the candidate is made.
    if report["status"] == "geometry_candidate_only":
        t, r = distances(truth, np.array([report["anchor_from_local"]]))
        report |= {
            "truth_translation_error_m": float(t[0]),
            "truth_rotation_error_deg": float(r[0]),
        }
    return report | {"case": case, "seed": seed}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, default=0)
    args = parser.parse_args()
    print(
        json.dumps(
            [
                simulate(args.seed, case)
                for case in ("overlap", "no_overlap", "ambiguous_twins", "coherent_alias")
            ],
            indent=2,
            allow_nan=False,
        )
    )


if __name__ == "__main__":
    main()
