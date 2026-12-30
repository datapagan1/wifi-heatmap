"""Small host reference for matched static surfels with explicit uncertainty.

Covariances are caller-supplied metric 3x3 matrices, not ARCore confidence.
This is a candidate geometry diagnostic, not a reconstruction or tracking
backend for a phone.
"""

import argparse
import itertools
import json
import math
from dataclasses import dataclass
from pathlib import Path


def checked_vector(value):
    import numpy as np

    vector = np.asarray(value, dtype=float)
    if vector.shape != (3,) or not np.isfinite(vector).all():
        raise ValueError("Expected finite 3D vector")
    return vector


def checked_covariance(value):
    import numpy as np

    cov = np.asarray(value, dtype=float)
    if (
        cov.shape != (3, 3)
        or not np.isfinite(cov).all()
        or not np.allclose(cov, cov.T, rtol=1e-10, atol=1e-12)
    ):
        raise ValueError("Expected symmetric finite metric 3x3 covariance")
    cov = (cov + cov.T) / 2
    try:
        np.linalg.cholesky(cov)
    except np.linalg.LinAlgError as error:
        raise ValueError("Expected positive definite covariance") from error
    return cov


def normal(value):
    import numpy as np

    value = checked_vector(value)
    length = np.linalg.norm(value)
    if not math.isfinite(length) or length <= 1e-12:
        raise ValueError("Degenerate surface normal")
    return value / length


def fuse(mean_a, cov_a, mean_b, cov_b, *, mode, weight=0.5):
    """Information update, or covariance intersection for unknown correlation.

    Independent means *independent errors*. CI does not assume independence,
    but needs conservative input covariance estimates and unbiased estimates.
    """
    import numpy as np

    a, b = checked_vector(mean_a), checked_vector(mean_b)
    pa, pb = checked_covariance(cov_a), checked_covariance(cov_b)
    if mode == "independent":
        wa, wb = 1.0, 1.0
    elif mode == "ci" and math.isfinite(weight) and 0 < weight < 1:
        wa, wb = weight, 1 - weight
    else:
        raise ValueError("Choose independent or CI with a strictly interior weight")
    ia = wa * np.linalg.solve(pa, np.eye(3))
    ib = wb * np.linalg.solve(pb, np.eye(3))
    information = ia + ib
    mean = np.linalg.solve(information, ia @ a + ib @ b)
    cov = np.linalg.solve(information, np.eye(3))
    return checked_vector(mean), checked_covariance((cov + cov.T) / 2)


def skew(v):
    import numpy as np

    x, y, z = checked_vector(v)
    return np.array([[0, -z, y], [z, 0, -x], [-y, x, 0]])


def point_and_covariance(u, v, z, intrinsics, rotation, translation, uvz_cov, pose_cov):
    """Propagate explicit independent image/range and camera-pose uncertainties.

    Pose error vector = [world-frame translation, world-frame orientation
    perturbation about camera centre]. Rotation error left-multiplies R,
    without rotating t. uvz = integer-centred pixels, optical-axis metres.
    Cross-correlation between the two input errors is NOT represented.
    """
    import numpy as np

    fx, fy, cx, cy = (intrinsics[k] for k in ("fx", "fy", "cx", "cy"))
    if not all(math.isfinite(x) for x in (u, v, z, fx, fy, cx, cy)) or min(fx, fy, z) <= 0:
        raise ValueError("Invalid ray or optical depth")
    r = np.asarray(rotation, dtype=float)
    if (
        r.shape != (3, 3)
        or not np.isfinite(r).all()
        or not np.allclose(r.T @ r, np.eye(3), atol=1e-7, rtol=0)
        or not math.isclose(np.linalg.det(r), 1.0, abs_tol=1e-7)
    ):
        raise ValueError("Expected proper rigid camera rotation")
    t = checked_vector(translation)
    pc = np.array([(u - cx) * z / fx, (v - cy) * z / fy, z])
    j_ray = np.array([[z / fx, 0, (u - cx) / fx], [0, z / fy, (v - cy) / fy], [0, 0, 1.0]])
    joint = np.asarray(pose_cov, dtype=float)
    if (
        joint.shape != (6, 6)
        or not np.isfinite(joint).all()
        or not np.allclose(joint, joint.T, rtol=1e-10, atol=1e-12)
        or np.linalg.eigvalsh((joint + joint.T) / 2).min() < -1e-12
    ):
        raise ValueError("Expected positive semidefinite 6D pose covariance")
    rp = r @ pc
    j_pose = np.hstack((np.eye(3), -skew(rp)))
    j_depth = r @ j_ray
    cov = j_depth @ checked_covariance(uvz_cov) @ j_depth.T + j_pose @ joint @ j_pose.T
    return checked_vector(rp + t), checked_covariance((cov + cov.T) / 2)


@dataclass
class Surfel:
    point: object
    covariance: object
    normal_sum: object
    observations: int = 1

    @property
    def normal(self):
        return normal(self.normal_sum)


class SurfelMap:
    """Frozen per-frame associations; one accepted update per surfel per view.

    Uses normal direction, local distance and normal-offset gates, then
    a Mahalanobis ranking. Under unknown correlation the latter is a
    heuristic association score (not a calibrated statistical test).
    """

    def __init__(
        self, *, mode, radius=0.09, max_normal_offset=0.04, min_normal_dot=0.85, mahalanobis2=11.345
    ):
        if (
            mode not in ("ci", "independent")
            or not all(
                math.isfinite(x) for x in (radius, max_normal_offset, min_normal_dot, mahalanobis2)
            )
            or not 0 < max_normal_offset <= radius
            or not 0 < min_normal_dot <= 1
            or mahalanobis2 <= 0
        ):
            raise ValueError("Invalid explicit fusion or association settings")
        self.mode = mode
        self.radius = radius
        self.max_normal_offset = max_normal_offset
        self.min_normal_dot = min_normal_dot
        self.mahalanobis2 = mahalanobis2
        self.surfels = []
        self.last_frame = None
        self.counts = dict(frames=0, observations=0, matched=0, new=0, conflicts=0)

    def cell(self, p):
        return tuple(math.floor(float(x) / self.radius) for x in p)

    def neighbors(self, grid, point):
        c = self.cell(point)
        for offset in itertools.product((-1, 0, 1), repeat=3):
            yield from grid.get(tuple(a + b for a, b in zip(c, offset)), ())

    def cost(self, surfel, observation):
        import numpy as np

        point, cov, n = observation
        delta = point - surfel.point
        sn = surfel.normal
        if (
            np.linalg.norm(delta) > self.radius
            or n @ sn < self.min_normal_dot
            or max(abs(delta @ n), abs(delta @ sn)) > self.max_normal_offset
        ):
            return None
        distance = float(delta @ np.linalg.solve(surfel.covariance + cov, delta))
        return distance if distance <= self.mahalanobis2 else None

    def add_frame(self, frame_id, observations):
        """One strictly increasing frame ID, in one coordinate system/segment.

        Observations are (point, covariance, oriented normal). This method
        intentionally does not infer a covariance from confidence or fuse
        repeated frames. Correlated errors across *different* frames still
        require CI (or separately calibrated shared-error model).
        """
        if (
            type(frame_id) is not int
            or frame_id < 0
            or self.last_frame is not None
            and frame_id <= self.last_frame
        ):
            raise ValueError("Frame IDs must be strictly increasing")
        obs = [
            (checked_vector(p), checked_covariance(cov), normal(n)) for p, cov, n in observations
        ]
        grid = {}
        for i, surfel in enumerate(self.surfels):
            grid.setdefault(self.cell(surfel.point), []).append(i)
        bids = []
        unmatched = []
        for i, measurement in enumerate(obs):
            matches = []
            for j in self.neighbors(grid, measurement[0]):
                cost = self.cost(self.surfels[j], measurement)
                if cost is not None:
                    matches.append((cost, j))
            if matches:
                best, j = min(matches)
                bids.append((best, i, j))
            else:
                unmatched.append(i)
        # Each surfel receives at most one observation from this frame.
        # If two observations claim one surface element, do not treat them
        # as independent or create a duplicate in the same patch.
        used = set()
        conflicts = 0
        for _, i, j in sorted(bids):
            if j in used:
                conflicts += 1
                continue
            used.add(j)
            s = self.surfels[j]
            p, cov, n = obs[i]
            w = s.observations / (s.observations + 1)
            mean, posterior = fuse(s.point, s.covariance, p, cov, mode=self.mode, weight=w)
            s.point, s.covariance = mean, posterior
            s.normal_sum = s.normal_sum + n
            s.observations += 1
        for i in unmatched:
            p, cov, n = obs[i]
            self.surfels.append(Surfel(p, cov, n))
        # New surfels created within a frame are not merged retrospectively;
        # that would implicitly treat neighboring pixels as independent.
        self.last_frame = frame_id
        for key, value in dict(
            frames=1,
            observations=len(obs),
            matched=len(used),
            new=len(unmatched),
            conflicts=conflicts,
        ).items():
            self.counts[key] += value

    def supported(self, min_observations=2):
        if type(min_observations) is not int or min_observations <= 0:
            raise ValueError("Invalid minimum observations")
        return [s for s in self.surfels if s.observations >= min_observations]


def synthetic_scene(seed=20261230, shared_sigma=0.03, frames=8):
    """Known metric surfaces, oracle oriented normals, synthetic noise only."""
    import numpy as np

    if not (
        math.isfinite(shared_sigma) and shared_sigma >= 0 and type(frames) is int and frames > 0
    ):
        raise ValueError("Invalid synthetic condition")
    rng = np.random.default_rng(seed)
    truth = np.array(
        [
            (i * 0.15, j * 0.15, z)
            for z in (0.0, 0.14)
            for i in range(-10, 11)
            if abs(i) >= 3
            for j in range(2, 13)
        ]
    )
    independent = np.array([0.008, 0.008, 0.02])
    common = np.array([0.0, 0.0, rng.normal(0, shared_sigma)])
    cov = np.diag(independent**2 + np.array([0.0, 0.0, shared_sigma**2]))
    # Explicit known normal, not derived from depth; both planes face same
    # direction to stress normal-offset disambiguation.
    n = np.array([0.0, 0.0, 1.0])
    measured = []
    for frame in range(frames):
        points = truth + common + rng.normal(0, independent, truth.shape)
        order = rng.permutation(len(points))
        measured.append([(points[i], cov, n) for i in order])
    return truth, measured


def benchmark(seed=20261230, shared_sigma=0.03, frames=8):
    import numpy as np
    from scipy.spatial import cKDTree

    truth, observations = synthetic_scene(seed, shared_sigma, frames)
    result = {}
    for mode in ("independent", "ci"):
        mapper = SurfelMap(mode=mode)
        for i, frame in enumerate(observations):
            mapper.add_frame(i, frame)
        kept = mapper.supported()
        points = np.array([s.point for s in kept]).reshape(-1, 3)
        if len(points):
            dist, index = cKDTree(truth).query(points)
            truth_dist = cKDTree(points).query(truth)[0]
            error = points[:, 2] - truth[index, 2]
            variances = np.array([s.covariance[2, 2] for s in kept])
            result[mode] = dict(
                **mapper.counts,
                supported=len(kept),
                precision_5cm=float(np.mean(dist <= 0.05)),
                coverage_5cm=float(np.mean(truth_dist <= 0.05)),
                normal_rmse_m=float(np.sqrt(np.mean(error**2))),
                normal_sigma_median_m=float(np.median(np.sqrt(variances))),
                doorway_points=int(np.sum(np.abs(points[:, 0]) < 0.3)),
            )
        else:
            result[mode] = dict(
                **mapper.counts,
                supported=0,
                precision_5cm=None,
                coverage_5cm=0,
                normal_rmse_m=None,
                normal_sigma_median_m=None,
                doorway_points=0,
            )
    return dict(
        seed=seed,
        shared_sigma_m=shared_sigma,
        frames=frames,
        known_points=len(truth),
        oracle_normals=True,
        results=result,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=int, default=20261230)
    parser.add_argument("--shared-sigma", type=float, default=0.03)
    parser.add_argument("--frames", type=int, default=8)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    result = benchmark(args.seed, args.shared_sigma, args.frames)
    payload = json.dumps(result, allow_nan=False, indent=2) + "\n"
    if args.output:
        with args.output.open("x", encoding="utf-8") as stream:
            stream.write(payload)
    print(payload, end="")


if __name__ == "__main__":
    main()
