"""Conservative axial reference bounds for a taped planar Depth trial (#239).

ARCore depth is camera-axis z, not ray range:
https://developers.google.com/ar/develop/java/depth/developer-guide
No ARCore pose or plane fit is used as reference. These are geometric bounds,
not calibrated uncertainty or a claim that the phone/operator meets them.
"""

import argparse
import json
import math


def axial_bounds(distance_m, placement_error_m, max_ray_radius, max_normal_angle_deg):
    """Bound z for every pixel on a known plane under declared physical limits.

    The plane is D metres from the lens center along its normal n, and the
    native-depth normalized ray is r=(x,y,1). Its axial intersection is D/(n·r).
    All rays satisfy hypot(x,y)<=max_ray_radius, all normals are within the
    stated angle of camera forward. The placement error must include tape,
    lens-center offset, and departure from the parallel guide. These assumptions
    must be independently bounded by the setup, not estimated by ARCore.
    """
    if not all(
        math.isfinite(x)
        for x in (distance_m, placement_error_m, max_ray_radius, max_normal_angle_deg)
    ):
        raise ValueError("Nonfinite reference")
    if not (
        0 <= placement_error_m < distance_m
        and max_ray_radius >= 0
        and 0 <= max_normal_angle_deg < 90
    ):
        raise ValueError("Invalid distance, placement, ray or angular bound")
    angle = math.radians(max_normal_angle_deg)
    radius = max_ray_radius
    low_dot = math.cos(angle) - radius * math.sin(angle)
    if low_dot <= 0:
        raise ValueError("Some rays may not intersect the forward plane")
    high_dot = (
        math.hypot(radius, 1)
        if math.atan(radius) <= angle
        else math.cos(angle) + radius * math.sin(angle)
    )
    return (distance_m - placement_error_m) / high_dot, (distance_m + placement_error_m) / low_dot


def relative_error_bounds(measured_axial_m, reference):
    """Bound (reported / true - 1), including sign; not a confidence interval."""
    low, high = reference
    if not (
        math.isfinite(measured_axial_m)
        and measured_axial_m > 0
        and math.isfinite(low)
        and math.isfinite(high)
        and 0 < low <= high
    ):
        raise ValueError("Expected finite positive measurement and ordered reference")
    return measured_axial_m / high - 1, measured_axial_m / low - 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--distance-m", type=float, required=True)
    parser.add_argument("--placement-error-m", type=float, required=True)
    parser.add_argument("--max-ray-radius", type=float, required=True)
    parser.add_argument("--max-normal-angle-deg", type=float, required=True)
    parser.add_argument(
        "--measured-m", type=float, help="Optional ROI median of valid axial samples"
    )
    args = parser.parse_args()
    bounds = axial_bounds(
        args.distance_m, args.placement_error_m, args.max_ray_radius, args.max_normal_angle_deg
    )
    result = dict(reference_axial_m=bounds, assumed=vars(args))
    if args.measured_m is not None:
        result["signed_relative_error_bounds"] = relative_error_bounds(args.measured_m, bounds)
    print(json.dumps(result, sort_keys=True, allow_nan=False))


if __name__ == "__main__":
    main()
