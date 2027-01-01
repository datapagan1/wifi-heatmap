"""Conservative conditional displacement bounds for a local alignment (#239).

The relative-pose prediction maps the beginning of a gap to its end. Its
6D uncertainty is additive translation in the end frame and a right/local
rotation perturbation. For a fixed candidate alignment, bound displacement of
each supplied later-frame point over the entire assumed ellipsoid, independent
of whether another plausible location has been mapped. This is a geometric
bound conditional on the uncertainty model, never a calibrated phone guarantee
or an acceptance decision. No fitting, identity assertion or pose application.
"""

import argparse
import hashlib
import json
import math
from pathlib import Path

from tools.reconstruction.stereo_vo import rigid

CHI2_6_99 = 16.812  # illustrative, assumes calibrated Gaussian tangent errors


def radii(covariance, gate=CHI2_6_99):
    """Project the joint ellipsoid onto Euclidean translation/rotation radii."""
    import numpy as np

    c = np.asarray(covariance, dtype=float)
    if (
        c.shape != (6, 6)
        or not np.isfinite(c).all()
        or not np.allclose(c, c.T, rtol=1e-10, atol=1e-12)
        or np.linalg.eigvalsh(c).min() < -1e-12
        or not math.isfinite(gate)
        or gate <= 0
    ):
        raise ValueError("Expected finite positive semidefinite covariance and gate")
    return tuple(
        math.sqrt(gate * max(0.0, float(np.linalg.eigvalsh(part).max())))
        for part in (c[:3, :3], c[3:, 3:])
    )


def point_bounds(mean, candidate, covariance, points, gate=CHI2_6_99):
    """Bound previous-frame position difference at supplied end-frame points.

    For true edge (R exp(w), t+d), ||d||<=rho and ||w||<=theta.
    Triangle inequality on inverse-mapped point gives the fixed candidate vs
    mean discrepancy plus rho plus 2sin(min(theta,pi)/2)*||point-t||.
    Marginal radii are conservative even with translation-rotation correlation.
    """
    import numpy as np

    mean, candidate = rigid(mean), rigid(candidate)
    points = np.asarray(points, dtype=float)
    if points.ndim != 2 or points.shape[1] != 3 or not len(points) or not np.isfinite(points).all():
        raise ValueError("Expected finite nonempty 3D points")
    rho, theta = radii(covariance, gate)
    chord = 2 * math.sin(min(theta, math.pi) / 2)
    mapped_mean = (points - mean[:3, 3]) @ mean[:3, :3]
    mapped_candidate = (points - candidate[:3, 3]) @ candidate[:3, :3]
    discrepancy = np.linalg.norm(mapped_candidate - mapped_mean, axis=1)
    return discrepancy + rho + chord * np.linalg.norm(points - mean[:3, 3], axis=1)


def mean_sphere_bound(mean, covariance, radius_m, gate=CHI2_6_99):
    """Candidate equals prediction mean; worst over a ball around end camera.

    A real candidate generally deviates from the mean and is assessed at its
    actual points with point_bounds. This optimistic diagnostic contains no
    observed candidate or geometry.
    """
    import numpy as np

    mean = rigid(mean)
    if not math.isfinite(radius_m) or radius_m < 0:
        raise ValueError("Expected finite nonnegative radius")
    rho, theta = radii(covariance, gate)
    return rho + 2 * math.sin(min(theta, math.pi) / 2) * (np.linalg.norm(mean[:3, 3]) + radius_m)


def summarize(path):
    """Read only previously retained development predictions, never rerun IMU."""
    import numpy as np

    raw = Path(path).read_bytes()
    source = json.loads(raw)
    rows = []
    for row in source["rows"]:
        if row["status"] != "scored":
            continue
        p = row["prediction"]
        actual = hashlib.sha256(json.dumps(p, sort_keys=True, allow_nan=False).encode()).hexdigest()
        if actual != row["prediction_sha256"]:
            raise ValueError("Prediction hash mismatch")
        mean = np.eye(4)
        mean[:3, :3] = p["relative_rotation"]
        mean[:3, 3] = p["relative_translation_m"]
        rows.append(
            dict(
                start_ns=row["start_ns"],
                duration_ns=row["duration_ns"],
                prediction_sha256=actual,
                sphere_bound_m={
                    str(r): mean_sphere_bound(mean, p["covariance"], r) for r in (0, 1, 3, 5)
                },
            )
        )
    return dict(
        room=source["room"],
        input_sha256=hashlib.sha256(raw).hexdigest(),
        source_rows=len(source["rows"]),
        rows=rows,
        applied=False,
        caveat="Start from mocap; candidate=mean, conditional on illustrative covariance. No certified confidence, identity or automatic alignment.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("result", type=Path)
    args = parser.parse_args()
    print(json.dumps(summarize(args.result), indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
