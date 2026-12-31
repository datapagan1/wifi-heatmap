"""Conditional position-only fixed-interval smoothing with one endpoint observation.

An explicit observed end-minus-start displacement is required. This is a
linear Gaussian baseline, not a way to discover loops from a trajectory.
It assumes diagonal, independent random-walk correction increments, and
an independent endpoint observation. It does not estimate ARCore/IMU
correlation, orientation, camera extrinsics, or absolute pose covariance.
"""


def smooth_loop(positions_m, increment_variance_m2, displacement_m, measurement_variance_m2):
    """Return a new relative translation estimate and conditional correction variance.

    Inputs are N x 3 positions in one unchanged metric coordinate frame,
    (N-1) x 3 positive per-axis increment variances, and independent
    three-axis endpoint displacement/variance vectors. The first position
    fixes the translation gauge. Endpoint displacement may be zero only
    when supported by an independent observation of a return to the mark.
    """
    import numpy as np

    positions = np.asarray(positions_m, dtype=float)
    increments = np.asarray(increment_variance_m2, dtype=float)
    displacement = np.asarray(displacement_m, dtype=float)
    measurement = np.asarray(measurement_variance_m2, dtype=float)
    if (
        positions.ndim != 2
        or positions.shape[1] != 3
        or len(positions) < 2
        or increments.shape != (len(positions) - 1, 3)
        or displacement.shape != (3,)
        or measurement.shape != (3,)
        or not all(np.isfinite(a).all() for a in (positions, increments, displacement, measurement))
        or (increments <= 0).any()
        or (measurement <= 0).any()
    ):
        raise ValueError("Require finite metric positions, displacement and positive variances")
    try:
        with np.errstate(over="raise", invalid="raise", divide="raise"):
            prior = np.vstack((np.zeros(3), np.cumsum(increments, axis=0)))
            innovation = displacement - (positions[-1] - positions[0])
            innovation_variance = prior[-1] + measurement
            gain = prior / innovation_variance
            correction = gain * innovation
            variance = prior * (1 - gain)
            corrected = positions + correction
    except FloatingPointError as error:
        raise ValueError("Loop position correction overflow") from error
    return dict(
        positions_m=corrected,
        correction_m=correction,
        correction_variance_m2=variance,
        endpoint_innovation_m=innovation,
        endpoint_innovation_variance_m2=innovation_variance,
    )
