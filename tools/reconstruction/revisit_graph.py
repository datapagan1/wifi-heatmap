"""Experimental fixed-anchor relative SE(3) revisit graph (#239).

No reference trajectory, absolute pose observations, new anchors, or image matching.
A group is one correlated observation. The right-local independent noise model
is a provisional development baseline, not a calibrated phone covariance.
"""

import copy
import math
from dataclasses import dataclass

from tools.reconstruction.rgbd_chain import timestamps
from tools.reconstruction.stereo_vo import rigid


@dataclass(frozen=True)
class Scales:
    """Explicit development settings; no production defaults."""

    local_translation_m: float
    local_rotation_rad: float
    loop_translation_m: float
    loop_rotation_rad: float
    max_innovation_squared: float

    def __post_init__(self):
        if not all(math.isfinite(x) and x > 0 for x in vars(self).values()):
            raise ValueError("Graph scales must be finite and positive")


def left_jacobian(phi):
    import numpy as np

    x, y, z = phi
    cross = np.array([[0, -z, y], [z, 0, -x], [-y, x, 0]])
    theta = np.linalg.norm(phi)
    if theta < 1e-4:
        a = 0.5 - theta**2 / 24
        b = 1 / 6 - theta**2 / 120
    else:
        a = (1 - np.cos(theta)) / theta**2
        b = (theta - np.sin(theta)) / theta**3
    return np.eye(3) + a * cross + b * cross @ cross


def exp_se3(xi):
    import numpy as np
    from scipy.spatial.transform import Rotation

    rho, phi = np.split(np.asarray(xi, dtype=float).reshape(6), 2)
    transform = np.eye(4)
    transform[:3, :3] = Rotation.from_rotvec(phi).as_matrix()
    transform[:3, 3] = left_jacobian(phi) @ rho
    return transform


def log_se3(transform):
    import numpy as np
    from scipy.spatial.transform import Rotation

    phi = Rotation.from_matrix(transform[:3, :3]).as_rotvec()
    rho = np.linalg.solve(left_jacobian(phi), transform[:3, 3])
    return np.r_[rho, phi]


def representatives(proposals, known):
    """Select one measurement per accepted correlation group, independent of reference."""
    groups = {}
    seen = set()
    endpoints = {}
    for row in proposals:
        if row["reason"] is not None:
            continue
        i, j, group = row["earlier"], row["later"], row["group"]
        inliers, error = row["inliers"], row["median_inlier_error_px"]
        if (
            type(i) is not int
            or type(j) is not int
            or i >= j
            or i not in known
            or j not in known
            or type(group) is not int
            or group < 0
            or type(inliers) is not int
            or inliers <= 0
            or not math.isfinite(error)
            or error < 0
            or (i, j) in seen
        ):
            raise ValueError("Malformed accepted revisit factor")
        rigid(row["later_in_earlier"])
        # A caller cannot pass correlated neighbouring endpoints as separate factors,
        # regardless of earlier/later roles. Recognizer already enforces this.
        for endpoint in (i, j):
            for adjacent in range(endpoint - 1, endpoint + 2):
                if adjacent in endpoints and endpoints[adjacent] != group:
                    raise ValueError("Overlapping independent correlation groups")
            endpoints[endpoint] = group
        seen.add((i, j))
        rank = (-inliers, error, i, j)
        if group not in groups or rank < groups[group][0]:
            groups[group] = rank, row
    if groups and sorted(groups) != list(range(len(groups))):
        raise ValueError("Nonconsecutive correlation groups")
    return [groups[g][1] for g in sorted(groups)]


def adjoint(transform):
    """SE(3) adjoint for tangent order [translation, rotation]."""
    import numpy as np

    r, (x, y, z) = transform[:3, :3], transform[:3, 3]
    cross = np.array([[0, -z, y], [z, 0, -x], [-y, x, 0]])
    return np.block([[r, cross @ r], [np.zeros((3, 3)), r]])


def innovation_squared(edges, measurement, local_sigma, loop_sigma):
    """First-order right-local covariance transport for a single loop interval.

    For Z1 exp(e1) Z2 exp(e2), the right perturbation is
    Ad(inv(Z2)) e1 + e2. Compose only the interval's original local edges.
    The independent, elapsed-time-scaled noises and small-error sum with the
    loop covariance are hypotheses, not a calibrated confidence or identity test.
    """
    import numpy as np

    chain, covariance = np.eye(4), np.zeros((6, 6))
    for edge, dt in edges:
        a = adjoint(np.linalg.inv(edge))
        covariance = a @ covariance @ a.T + np.diag(local_sigma**2 * dt)
        chain = chain @ edge
    error = log_se3(np.linalg.inv(chain) @ measurement)
    total = covariance + np.diag(loop_sigma**2)
    return float(error @ np.linalg.solve(total, error))


def solve_graph(poses, times_ns, proposals, scales):
    """Return a reviewable candidate on the original timeline, not app data.

    Refuse a whole loop factor when its innovation is implausible under the
    declared provisional model, then plain relative least squares. Missing key
    images inside an intact chain may be skipped; a real native chain break
    must already have removed the subsequent anchor (validated by the caller).
    No independent absolute priors or reference input. The gate cannot establish
    identity, and individually plausible groups can still produce bad candidates.
    """
    import numpy as np
    from scipy.optimize import least_squares
    from scipy.sparse import lil_matrix

    times = timestamps(times_ns)
    if len(poses) != len(times):
        raise ValueError("Invalid graph timeline")
    known_ids = [i for i, pose in enumerate(poses) if pose is not None]
    known = {i: rigid(poses[i]) for i in known_ids}
    if known_ids and (known_ids[0] != 0 or not np.allclose(known[0], np.eye(4), atol=1e-10)):
        raise ValueError("Missing or shifted first anchor")
    kept = representatives(proposals, known)
    selected = [
        dict(
            group=row["group"],
            earlier=row["earlier"],
            later=row["later"],
            inliers=row["inliers"],
            innovation_squared=None,
            applied=False,
        )
        for row in kept
    ]

    def unchanged(reason):
        return dict(poses=copy.deepcopy(poses), selected=selected, status=reason)

    if not kept:
        return unchanged("no_accepted_group")

    edges = [
        (i, j, np.linalg.inv(known[i]) @ known[j], (times[j] - times[i]) / 1e9)
        for i, j in zip(known_ids, known_ids[1:])
    ]
    local_sigma = np.array([scales.local_translation_m] * 3 + [scales.local_rotation_rad] * 3)
    loop_sigma = np.array([scales.loop_translation_m] * 3 + [scales.loop_rotation_rad] * 3)
    active = []
    for row, entry in zip(kept, selected, strict=True):
        i, j = row["earlier"], row["later"]
        measurement = rigid(row["later_in_earlier"])
        score = innovation_squared(
            [(z, dt) for a, b, z, dt in edges if i <= a < b <= j],
            measurement,
            local_sigma,
            loop_sigma,
        )
        if math.isfinite(score):
            entry["innovation_squared"] = score
            if score <= scales.max_innovation_squared:
                active.append((i, j, measurement, loop_sigma, entry))
    if not active:
        return unchanged("all_innovations_refused")

    factors = [(i, j, z, local_sigma * math.sqrt(dt)) for i, j, z, dt in edges] + [
        (i, j, z, sigma) for i, j, z, sigma, _ in active
    ]
    factors = [(i, j, np.linalg.inv(z), sigma) for i, j, z, sigma in factors]
    node_cols = {i: slice(6 * n, 6 * n + 6) for n, i in enumerate(known_ids[1:])}
    size = 6 * len(node_cols)
    pattern = lil_matrix((6 * len(factors), size), dtype=int)
    for n, (i, j, _, _) in enumerate(factors):
        for node in (i, j):
            if node in node_cols:
                pattern[6 * n : 6 * n + 6, node_cols[node]] = 1

    def unpack(x):
        return {i: known[i] if i == 0 else known[i] @ exp_se3(x[node_cols[i]]) for i in known_ids}

    def residual(x):
        current = unpack(x)
        return np.concatenate(
            [
                log_se3(inverse @ np.linalg.inv(current[i]) @ current[j]) / sigma
                for i, j, inverse, sigma in factors
            ]
        )

    result = least_squares(
        residual,
        np.zeros(size),
        jac_sparsity=pattern.tocsr(),
        max_nfev=200,
        ftol=1e-8,
        xtol=1e-8,
        gtol=1e-8,
    )
    if not result.success or not np.isfinite(result.x).all() or not math.isfinite(result.cost):
        return unchanged("solver_refused")
    for *_, entry in active:
        entry["applied"] = True
    corrected = unpack(result.x)
    return dict(
        poses=[corrected[i].tolist() if i in corrected else None for i in range(len(poses))],
        selected=selected,
        status="candidate",
        cost=float(result.cost),
    )
