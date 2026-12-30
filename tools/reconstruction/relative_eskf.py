"""One-pose stochastic-clone ESKF for relative metric visual observations.

A clone is an exact copy of the previous uncertain pose, not an independent
absolute observation. Shared-image temporal measurement correlation is NOT
estimated by this minimal filter; empirical covariance inflation is sensitivity
analysis, not a calibrated uncertainty guarantee.
"""

import math

from tools.reconstruction.eskf import (
    BA,
    BG,
    TH,
    P,
    V,
    covariance,
    exp_so3,
    log_so3,
    right_jacobian,
    skew,
)
from tools.reconstruction.stereo_vo import rigid


def relative_prediction(p, r, previous_p, previous_r):
    """Previous→current transform and local tangent Jacobian of its prediction."""
    import numpy as np

    translation = r.T @ (previous_p - p)
    orientation = r.T @ previous_r
    h = np.zeros((6, 21))
    h[:3, P] = -r.T
    h[:3, TH] = skew(translation)
    h[:3, 15:18] = r.T
    h[3:, TH] = -orientation.T
    h[3:, 18:21] = np.eye(3)
    return translation, orientation, h


def camera_edge_to_imu(edge, camera_to_imu, camera_cov):
    """Conjugate relative transform and transport camera tangent covariance.

    Translation noise is additive in the current camera frame; rotation noise
    is the right perturbation in the previous camera frame.
    """
    import numpy as np

    camera_to_imu = rigid(camera_to_imu)
    edge = rigid(edge)
    transformed = camera_to_imu @ edge @ np.linalg.inv(camera_to_imu)
    a, offset = camera_to_imu[:3, :3], camera_to_imu[:3, 3]
    j = np.zeros((6, 6))
    j[:3, :3] = a
    j[:3, 3:] = transformed[:3, :3] @ skew(offset) @ a
    j[3:, 3:] = a
    cov = j @ covariance(camera_cov, 6) @ j.T
    return transformed, covariance((cov + cov.T) / 2, 6)


class RelativeESKF:
    """One exact pose clone with current↔clone cross covariance.

    The caller advances one observed edge at a time. A missing/rejected edge
    retires its previous clone and clones the current prediction for the next
    edge; no stale measurement is carried forward.
    """

    def __init__(self, model):
        self.model = model
        self.clone_current()

    def clone_current(self):
        import numpy as np

        m = self.model
        select = np.zeros((6, 15))
        select[:3, P] = np.eye(3)
        select[3:, TH] = np.eye(3)
        self.previous_p = m.p.copy()
        self.previous_r = m.r.copy()
        self.cross = m.cov @ select.T
        self.clone_cov = select @ m.cov @ select.T

    def propagate(self, dt, accel, gyro):
        phi = self.model.propagate(dt, accel, gyro)
        self.cross = phi @ self.cross

    def update(self, edge, measurement_cov, *, gate=16.812):
        """Correct p,v,R,IMU biases from a relative metric 6D edge.

        Uses the full joint covariance even though the exact clone makes the
        joint matrix initially singular. The innovation remains positive
        definite because measurement covariance is positive definite.
        """
        import numpy as np

        if not math.isfinite(gate) or gate <= 0:
            raise ValueError("Require finite positive innovation gate")
        edge = rigid(edge)
        measurement_cov = covariance(measurement_cov, 6)
        m = self.model
        t, r, h = relative_prediction(m.p, m.r, self.previous_p, self.previous_r)
        residual = np.concatenate((edge[:3, 3] - t, log_so3(r.T @ edge[:3, :3])))
        joint = np.block([[m.cov, self.cross], [self.cross.T, self.clone_cov]])
        s = h @ joint @ h.T + measurement_cov
        nis = float(residual @ np.linalg.solve(s, residual))
        if nis > gate:
            self.clone_current()
            return dict(accepted=False, nis=nis)
        # Only the current-state marginal survives. Joseph rows account for
        # correlations with the retired clone; correcting the clone itself is
        # unnecessary because it is discarded after this edge.
        k = np.linalg.solve(s, (joint[:15] @ h.T).T).T
        delta = k @ residual
        i_kh = np.eye(21)[:15] - k @ h
        post = i_kh @ joint @ i_kh.T + k @ measurement_cov @ k.T
        reset = np.eye(15)
        reset[TH, TH] = right_jacobian(delta[TH])
        post = reset @ post @ reset.T
        m.cov = covariance((post + post.T) / 2, 15)
        m.p += delta[P]
        m.v += delta[V]
        m.r = m.r @ exp_so3(delta[TH])
        m.ba += delta[BA]
        m.bg += delta[BG]
        self.clone_current()
        return dict(accepted=True, nis=nis)
