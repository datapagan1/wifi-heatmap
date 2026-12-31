"""Experimental fixed-interval yaw correction from an independent relative heading.

The small-error angular random-walk baseline leaves roll, pitch and the start
gauge unchanged. It neither discovers a loop nor estimates heading from images,
IMU or Wi-Fi. The caller must supply independently observed relative heading;
the endpoint residual is ambiguous at a half turn. Position uncertainty and
translation/yaw correlations are not modeled.
"""


def smooth_loop_yaw(
    positions_m, yaw_rad, increment_variance_rad2, relative_heading_rad, measurement_variance_rad2
):
    """Correct estimated yaw and re-integrate the estimated local increments.

    Positions are N x 3 in the same Y-up frame as the fixture; positive yaw
    turns forward (-Z) toward +X. Yaw has one value per position; it can cross
    the +/- pi branch. Angular variances are positive per-step (N-1) and scalar
    observation variance. The heading observation is end-minus-start, modulo
    one turn, not an absolute compass heading or a same-position assertion.

    The nearest angular innovation assumes small accumulated heading error.
    Returned heading is input heading plus correction, not newly unwrapped.
    Returned position comes only from estimated increments rotated by the
    midpoint correction; a separate translation factor may follow. Returned
    variance is conditional yaw correction variance, NOT trajectory covariance.
    """
    import numpy as np

    positions = np.asarray(positions_m, dtype=float)
    yaw = np.asarray(yaw_rad, dtype=float)
    increments = np.asarray(increment_variance_rad2, dtype=float)
    observation = np.asarray(relative_heading_rad, dtype=float)
    measurement = np.asarray(measurement_variance_rad2, dtype=float)
    if (
        positions.ndim != 2
        or positions.shape[1] != 3
        or len(positions) < 2
        or yaw.shape != (len(positions),)
        or increments.shape != (len(positions) - 1,)
        or observation.ndim != 0
        or measurement.ndim != 0
        or not all(
            np.isfinite(a).all() for a in (positions, yaw, increments, observation, measurement)
        )
        or (increments <= 0).any()
        or measurement <= 0
    ):
        raise ValueError(
            "Require finite Y-up positions, yaw, relative heading and positive variances"
        )
    try:
        with np.errstate(over="raise", invalid="raise", divide="raise"):
            prior = np.r_[0.0, np.cumsum(increments)]
            innovation = (observation - (yaw[-1] - yaw[0]) + np.pi) % (2 * np.pi) - np.pi
            if abs(abs(innovation) - np.pi) < 1e-12:
                raise ValueError("Ambiguous half-turn heading innovation")
            innovation_variance = prior[-1] + measurement
            gain = prior / innovation_variance
            correction = gain * innovation
            variance = prior * (1 - gain)
            # World yaw correction at the midpoint rotates the estimated step,
            # equivalent to recovering its local displacement and reprojecting
            # with corrected heading; we never use ground-truth displacement.
            midpoint = (correction[:-1] + correction[1:]) / 2
            x, y, z = np.diff(positions, axis=0).T
            c, s = np.cos(midpoint), np.sin(midpoint)
            rotated = np.column_stack((c * x - s * z, y, s * x + c * z))
            corrected_positions = np.vstack(
                (positions[0], positions[0] + np.cumsum(rotated, axis=0))
            )
            corrected_yaw = yaw + correction
    except FloatingPointError as error:
        raise ValueError("Loop yaw correction overflow") from error
    return dict(
        positions_m=corrected_positions,
        yaw_rad=corrected_yaw,
        correction_rad=correction,
        correction_variance_rad2=variance,
        endpoint_innovation_rad=float(innovation),
        endpoint_innovation_variance_rad2=float(innovation_variance),
    )
