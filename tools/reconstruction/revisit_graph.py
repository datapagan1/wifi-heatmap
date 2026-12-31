"""Experimental fixed-anchor relative SE(3) revisit graph (#239).

No reference trajectory, absolute pose observations, new anchors, or image matching.
A group is one correlated observation; independent edge noise and a shared local
tangent bias are development sensitivity models, not calibrated phone covariance.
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
    huber_delta: float
    switch_prior: float
    bias_translation_m_per_s: float
    bias_rotation_rad_per_s: float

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


def block_huber(vector, delta):
    """Vector residual with squared norm equal to isotropic Huber cost times two."""
    import numpy as np

    mag = np.linalg.norm(vector)
    if mag <= delta:
        return vector
    return vector * np.sqrt((2 * delta * mag - delta**2) / mag**2)


def solve_graph(poses, times_ns, proposals, scales, *, method, shared_bias=False):
    """Return candidate poses on the identical timeline; never apply to app data.

    The first native RGB anchor is fixed exactly. Every local edge is the original
    relative pose between successive available anchored 1 Hz nodes, including gaps
    of key pictures inside an otherwise intact native chain. Poses after an actual
    native chain break must already be null (export validation is the caller's job).
    No independent absolute pose priors. For the optional shared bias, positive dt
    multiplies the same local SE(3) tangent rate on each edge, with one zero prior.
    """
    import numpy as np
    from scipy.optimize import least_squares
    from scipy.sparse import lil_matrix

    times = timestamps(times_ns)
    if len(poses) != len(times) or method not in ("huber", "switchable"):
        raise ValueError("Invalid graph timeline or method")
    if type(shared_bias) is not bool:
        raise ValueError("Invalid shared bias option")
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
            switch=None,
            applied=False,
        )
        for row in kept
    ]

    def unchanged(reason):
        return dict(
            poses=copy.deepcopy(poses),
            selected=selected,
            status=reason,
            method=method,
            shared_bias=shared_bias,
            bias_rate=None,
        )

    if not kept:
        return unchanged("no_accepted_group")

    edges = [
        (i, j, np.linalg.inv(known[i]) @ known[j], (times[j] - times[i]) / 1e9)
        for i, j in zip(known_ids, known_ids[1:])
    ]
    node_cols = {i: slice(6 * n, 6 * n + 6) for n, i in enumerate(known_ids[1:])}
    bias_start = 6 * len(node_cols)
    local_base = bias_start + (6 if shared_bias else 0)
    local_sigma = np.array([scales.local_translation_m] * 3 + [scales.local_rotation_rad] * 3)
    loop_sigma = np.array([scales.loop_translation_m] * 3 + [scales.loop_rotation_rad] * 3)
    bias_sigma = np.array(
        [scales.bias_translation_m_per_s] * 3 + [scales.bias_rotation_rad_per_s] * 3
    )

    def optimize(active, switches=None, initial=None):
        switching = method == "switchable" and switches is None
        size = local_base + (len(active) if switching else 0)
        residual_size = 6 * (len(edges) + len(active)) + (6 if shared_bias else 0)
        residual_size += len(active) if switching else 0
        pattern = lil_matrix((residual_size, size), dtype=int)
        cursor = 0

        def mark(i, j):
            for node in (i, j):
                if node in node_cols:
                    pattern[cursor : cursor + 6, node_cols[node]] = 1

        for i, j, _, _ in edges:
            mark(i, j)
            if shared_bias:
                pattern[cursor : cursor + 6, bias_start:local_base] = 1
            cursor += 6
        if shared_bias:
            pattern[cursor : cursor + 6, bias_start:local_base] = 1
            cursor += 6
        for n, row in enumerate(active):
            mark(row["earlier"], row["later"])
            if switching:
                pattern[cursor : cursor + 7, local_base + n] = 1
            cursor += 7 if switching else 6

        def unpack(x):
            return {
                i: known[i] if i == 0 else known[i] @ exp_se3(x[node_cols[i]]) for i in known_ids
            }

        def residual(x):
            current = unpack(x)
            bias = x[bias_start:local_base] if shared_bias else np.zeros(6)
            values = []
            for i, j, measurement, dt in edges:
                # A shared body-tangent rate is one nuisance parameter, NOT per-edge bias.
                predicted = np.linalg.inv(current[i]) @ current[j]
                model = measurement @ exp_se3(dt * bias)
                values.extend(
                    log_se3(np.linalg.inv(model) @ predicted) / (local_sigma * math.sqrt(dt))
                )
            if shared_bias:
                values.extend(bias / bias_sigma)
            for n, row in enumerate(active):
                i, j = row["earlier"], row["later"]
                measurement = np.asarray(row["later_in_earlier"], float)
                predicted = np.linalg.inv(current[i]) @ current[j]
                vector = log_se3(np.linalg.inv(measurement) @ predicted) / loop_sigma
                if method == "huber":
                    values.extend(block_huber(vector, scales.huber_delta))
                elif switching:
                    switch = x[local_base + n]
                    values.extend(switch * vector)
                    values.append(math.sqrt(scales.switch_prior) * (1 - switch))
                else:
                    values.extend(switches[n] * vector)
            return np.asarray(values)

        start = np.zeros(size)
        if initial is not None:
            start[:local_base] = initial[:local_base]
        if switching:
            start[local_base:] = 1
        lower, upper = np.full(size, -np.inf), np.full(size, np.inf)
        if switching:
            lower[local_base:], upper[local_base:] = 0, 1
        result = least_squares(
            residual,
            start,
            bounds=(lower, upper),
            jac_sparsity=pattern.tocsr(),
            max_nfev=200,
            ftol=1e-8,
            xtol=1e-8,
            gtol=1e-8,
        )
        return result, unpack

    first, unpack = optimize(kept)
    if not first.success or not np.isfinite(first.x).all():
        return unchanged("solver_refused")
    active = kept
    if method == "switchable":
        switch_values = first.x[local_base:]
        active = []
        active_switches = []
        for row, switch, entry in zip(kept, switch_values, selected, strict=True):
            entry["switch"] = float(switch)
            if switch >= 0.5:
                active.append(row)
                active_switches.append(switch)
        if not active:
            return unchanged("all_switches_refused")
        # Remove inactive factors completely; a rejected constraint must not pull the
        # retained path even by a small residual weight.
        result, unpack = optimize(active, switches=active_switches, initial=first.x)
        if not result.success or not np.isfinite(result.x).all():
            return unchanged("solver_refused")
        for entry in selected:
            entry["applied"] = entry["switch"] >= 0.5
    else:
        result = first
        for entry in selected:
            entry["applied"] = True
    corrected = unpack(result.x)
    return dict(
        poses=[corrected[i].tolist() if i in corrected else None for i in range(len(poses))],
        selected=selected,
        status="candidate",
        method=method,
        shared_bias=shared_bias,
        bias_rate=result.x[bias_start:local_base].tolist() if shared_bias else None,
        cost=float(result.cost),
    )
