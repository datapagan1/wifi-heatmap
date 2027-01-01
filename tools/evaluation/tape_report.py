"""Parse the numeric taped-depth diagnostic (#239), without retaining images or poses.

Independent physical bounds are optional; without them the report is exploratory.
Compare raw confidence bands and smoothed readings separately. Intervals describe
compatibility with the declared bounds, not confidence intervals or validation.
"""

import argparse
import json
import math
import re
import sys
from dataclasses import dataclass

from tools.evaluation import edge_reference

BANDS = ("raw_all", "raw_128", "raw_192", "smooth")
KINDS = ("raw", "smooth")
ROI_RADIUS = 0.15
MIN_IMAGES = 5
MIN_LEGS_PER_WAY = 2


def fields(line, kind, expected):
    tag, *items = line.split()
    if tag != kind or len(items) != len(expected):
        raise ValueError(f"Expected {kind} with exactly {expected}")
    result = {}
    for item in items:
        key, sep, value = item.partition("=")
        if not sep or not value or key not in expected or key in result:
            raise ValueError(f"Invalid or duplicate {kind} field: {key}")
        result[key] = value
    return result


def integer(value, *, minimum=0, maximum=None):
    if not re.fullmatch(r"[0-9]{1,12}", value):
        raise ValueError("Invalid count")
    result = int(value)
    if result < minimum or (maximum is not None and result > maximum):
        raise ValueError("Count outside bounds")
    return result


def number(value, *, optional=False, low=0, high=None):
    if value == "-" and optional:
        return None
    if not re.fullmatch(r"-?[0-9]{1,12}(?:\.[0-9]{1,9})?", value):
        raise ValueError("Invalid numeric field")
    result = float(value)
    if not math.isfinite(result) or result < low or (high is not None and result > high):
        raise ValueError("Number outside bounds")
    return result


def yes_no(value):
    if value not in ("yes", "no"):
        raise ValueError("Expected yes or no")
    return value == "yes"


def vector(value, length, **kwargs):
    parts = value.split("/")
    if len(parts) != length:
        raise ValueError("Wrong number of slash-separated values")
    return [number(part, **kwargs) for part in parts]


def parse_depth(line, n, band):
    d = fields(
        line,
        "depth",
        "n band images few axial_m iqr_mm plane_m wide residual_mm angle_deg spread_mm points".split(),
    )
    if integer(d["n"]) != n or d["band"] != band:
        raise ValueError("Wrong leg or band")
    result = {k: integer(d[k]) for k in ("images", "few", "wide")}
    for k in ("axial_m", "iqr_mm", "plane_m", "residual_mm", "angle_deg", "spread_mm", "points"):
        result[k] = number(d[k], optional=True, high=90 if k == "angle_deg" else None)
    if result["wide"] > result["images"]:
        raise ValueError("More wide fits than measured images")
    for count, keys in (
        ("images", ("axial_m", "iqr_mm", "spread_mm", "points")),
        ("wide", ("plane_m", "residual_mm", "angle_deg")),
    ):
        if any((result[k] is not None) != (result[count] > 0) for k in keys):
            raise ValueError("Count and missing statistics disagree")
    if result["images"] and (result["axial_m"] <= 0 or result["points"] < 30):
        raise ValueError("An eligible image needs positive depth and at least 30 points")
    return result


def parse_report(text):
    """The agreed exact field schema; reject partial, extra or contradictory lines."""
    if len(text) > 65536 or not text.isascii():
        raise ValueError("Expected a small ASCII numeric report")
    lines = text.strip().splitlines()
    # UI device metadata is not retained. Cross-check the repeated run data.
    heading = None
    heading_stopped = False
    if lines and lines[0].startswith("Taped depth, "):
        lines.pop(0)
        heading = (
            re.fullmatch(r"Distance ([123]) m, slide ([0-9]{1,3}) cm", lines.pop(0))
            if lines
            else None
        )
        if heading is None:
            raise ValueError("Invalid report heading")
        if lines and lines[0] == "Stopped early":
            heading_stopped = True
            lines.pop(0)
    it = iter(lines)

    def next_line():
        line = next(it, None)
        if not line:
            raise ValueError("Truncated or blank report line")
        return line

    row = fields(next_line(), "run", "distance_m slide_cm closure_mm legs stopped".split())
    distance = integer(row["distance_m"], minimum=1, maximum=3)
    slide = integer(row["slide_cm"], minimum=20, maximum=200)
    count = integer(row["legs"], maximum=6)
    stopped = yes_no(row["stopped"])
    closure = number(row["closure_mm"], optional=True)
    if heading and (
        tuple(map(int, heading.groups())) != (distance, slide) or heading_stopped != stopped
    ):
        raise ValueError("Heading and numeric run disagree")
    if stopped != (count < 6) or (closure is None) != stopped:
        raise ValueError("Run completion and closure disagree")
    legs = []
    for n in range(1, count + 1):
        row = fields(
            next_line(),
            "leg",
            "n way void lost gap_ms travel_mm sideways_mm heading_deg rest_mm".split(),
        )
        way = "out" if n % 2 else "back"
        if integer(row["n"]) != n or row["way"] != way:
            raise ValueError("Legs must be sequential and alternate")
        void, lost = yes_no(row["void"]), integer(row["lost"])
        gap = integer(row["gap_ms"])
        # The true gap >200ms is void, but the display rounds to whole ms.
        if (not void and (lost > 0 or gap > 200)) or (void and lost == 0 and gap < 200):
            raise ValueError("Void, loss count and gap disagree")
        leg = dict(n=n, way=way, void=void, lost=lost, gap_ms=gap)
        leg |= {
            k: number(row[k], optional=k == "sideways_mm", high=180 if k == "heading_deg" else None)
            for k in ("travel_mm", "sideways_mm", "heading_deg")
        }
        leg["rest_mm"] = vector(row["rest_mm"], 2)
        if legs and legs[-1]["rest_mm"][1] != leg["rest_mm"][0]:
            raise ValueError("Adjacent legs disagree on shared resting mark")
        leg["depth"] = {} if void else {band: parse_depth(next_line(), n, band) for band in BANDS}
        if not void:
            raw = [leg["depth"][band] for band in BANDS[:3]]
            if len({d["images"] + d["few"] for d in raw}) != 1 or not (
                raw[0]["images"] >= raw[1]["images"] >= raw[2]["images"]
            ):
                raise ValueError("Nested raw confidence bands disagree")
        legs.append(leg)
    image_counts = {}
    for kind in KINDS:
        row = fields(
            next_line(),
            "images",
            "kind new used edge old missing invalid unpaired same lag_ms".split(),
        )
        if row["kind"] != kind:
            raise ValueError("Wrong image kind")
        d = {
            k: integer(row[k])
            for k in ("new", "used", "edge", "old", "missing", "invalid", "unpaired", "same")
        }
        d["lag_ms"] = vector(row["lag_ms"], 3, optional=True, low=-1e12)
        if d["new"] != d["used"] + d["edge"] or d["same"] > d["new"]:
            raise ValueError("Image accounting disagrees")
        if d["unpaired"] > d["used"] + d["invalid"] or (kind == "smooth" and d["unpaired"]):
            raise ValueError("Unpaired image count disagrees")
        lag = d["lag_ms"]
        if d["new"]:
            if None in lag or not 0 <= lag[0] <= lag[1] <= lag[2] or (d["same"] and lag[0] != 0):
                raise ValueError("Missing or invalid image lag")
        elif lag != [None] * 3:
            raise ValueError("Lag supplied with no new images")
        band = "raw_all" if kind == "raw" else "smooth"
        used = sum(
            leg["depth"][band]["images"] + leg["depth"][band]["few"]
            for leg in legs
            if not leg["void"]
        )
        if used > d["used"] or (
            not stopped and all(not leg["void"] for leg in legs) and used != d["used"]
        ):
            raise ValueError("Run and leg image counts disagree")
        image_counts[kind] = d
    if next(it, None) is not None:
        raise ValueError("Unexpected trailing report lines")
    return dict(
        distance_m=distance,
        slide_cm=slide,
        closure_mm=closure,
        stopped=stopped,
        legs=legs,
        images=image_counts,
    )


@dataclass(frozen=True)
class PhysicalBounds:
    """Measurements independent of ARCore, all in metres except angle in degrees.

    endpoint_error includes tape and lens placement; guide_error bounds the
    whole path's normal departure beyond either endpoint. Travel error bounds
    true lens-to-lens straight displacement, not path length.
    """

    left_m: float
    right_m: float
    endpoint_error_m: float
    guide_error_m: float
    max_normal_angle_deg: float
    travel_m: float
    travel_error_m: float

    def standoff(self):
        if not all(math.isfinite(x) for x in vars(self).values()) or not (
            min(self.left_m, self.right_m, self.travel_m) > 0
            and min(self.endpoint_error_m, self.guide_error_m, self.travel_error_m) >= 0
            and self.travel_error_m < self.travel_m
        ):
            raise ValueError("Invalid independent physical bounds")
        low = min(self.left_m, self.right_m) - self.endpoint_error_m - self.guide_error_m
        high = max(self.left_m, self.right_m) + self.endpoint_error_m + self.guide_error_m
        return low, high

    def axial(self):
        low, high = self.standoff()
        return edge_reference.axial_bounds(
            (low + high) / 2, (high - low) / 2, ROI_RADIUS, self.max_normal_angle_deg
        )


def analyze(report, bounds=None):
    """Keep all legs and bands, including void/insufficient, with no fitted correction."""
    reference = bounds.axial() if bounds else None
    rows = []
    for leg in report["legs"]:
        for band in BANDS:
            d = leg["depth"].get(band)
            row = dict(n=leg["n"], way=leg["way"], band=band, result="insufficient")
            if leg["void"]:
                row["reason"] = "void leg"
            elif not reference:
                row["reason"] = "independent physical bounds absent"
            elif d["images"] < MIN_IMAGES or leg["travel_mm"] <= 0.05 or leg["sideways_mm"] is None:
                row["reason"] = "insufficient images or measured travel"
            else:
                # UI rounds axial to 1 mm and travel to 0.1 mm. Take conservative
                # extrema, not the midpoint as if it were the exact sensor value.
                low = edge_reference.relative_to_path(
                    d["axial_m"] - 0.0005,
                    reference,
                    (leg["travel_mm"] + 0.05) / 1000,
                    bounds.travel_m,
                    bounds.travel_error_m,
                )
                high = edge_reference.relative_to_path(
                    d["axial_m"] + 0.0005,
                    reference,
                    (leg["travel_mm"] - 0.05) / 1000,
                    bounds.travel_m,
                    bounds.travel_error_m,
                )
                depth = (low["depth_error"][0], high["depth_error"][1])
                path = (high["path_error"][0], low["path_error"][1])
                relative = (
                    low["relative_depth_path_error"][0],
                    high["relative_depth_path_error"][1],
                )
                row |= dict(
                    result="bounded",
                    depth_error=depth,
                    path_error=path,
                    relative_depth_path_error=relative,
                    tolerance_3pct=edge_reference.classify(relative, 0.03),
                    tolerance_5pct=edge_reference.classify(relative, 0.05),
                )
                # Plane fits share the axial samples; do not call them independent evidence.
                # Same-image-set medians under a common scale should have overlapping bounds.
                if d["wide"] == d["images"] and d["plane_m"] > 0.0005:
                    plane_reference = bounds.standoff()
                    plane_error = (
                        edge_reference.relative_error_bounds(
                            d["plane_m"] - 0.0005, plane_reference
                        )[0],
                        edge_reference.relative_error_bounds(
                            d["plane_m"] + 0.0005, plane_reference
                        )[1],
                    )
                    row["plane_error"] = plane_error
                    if edge_reference.constant_overlap((depth, plane_error)) is None:
                        row |= dict(
                            result="exploratory",
                            plane_consistency="disjoint",
                            reason="axial and plane medians disagree under common-scale bounds",
                        )
                    else:
                        row["plane_consistency"] = "not_disjoint"
                else:
                    row["plane_consistency"] = "insufficient_matching_fits"
            if (
                band != "smooth"
                and report["images"]["raw"]["unpaired"]
                and row["result"] == "bounded"
            ):
                row |= dict(
                    result="exploratory",
                    reason="raw confidence timestamps unpaired; all raw bands affected",
                )
            rows.append(row)
    summaries = {}
    for band in BANDS:
        eligible = [r for r in rows if r["band"] == band and r["result"] == "bounded"]
        counts = {way: sum(r["way"] == way for r in eligible) for way in ("out", "back")}
        summary = dict(eligible_legs=counts, result="insufficient")
        if not report["stopped"] and min(counts.values()) >= MIN_LEGS_PER_WAY:
            overlap = edge_reference.constant_overlap(
                r["relative_depth_path_error"] for r in eligible
            )
            summary |= dict(
                result="constant_compatible" if overlap is not None else "disjoint",
                relative_common_interval=overlap,
            )
        summaries[band] = summary
    return dict(
        report=report,
        physical_bounds=vars(bounds) if bounds else None,
        reference_axial_m=reference,
        legs=rows,
        bands=summaries,
        note="Conditional on independently bounded placement and facing. "
        "Plane fits are descriptive and share the same data. "
        "Smoothed depth is not independent raw evidence; no correction or validation.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", help="Numeric report file, or - for stdin")
    keys = list(PhysicalBounds.__dataclass_fields__)
    for key in keys:
        parser.add_argument("--" + key.replace("_", "-"), type=float)
    args = parser.parse_args()
    values = {k: getattr(args, k) for k in keys}
    if any(v is not None for v in values.values()) and any(v is None for v in values.values()):
        parser.error("Provide all independent physical bounds, or none")
    try:
        if args.report == "-":
            source = sys.stdin.read(65537)
        else:
            with open(args.report, encoding="utf-8") as f:
                source = f.read(65537)
        bounds = PhysicalBounds(**values) if all(v is not None for v in values.values()) else None
        print(json.dumps(analyze(parse_report(source), bounds), sort_keys=True, allow_nan=False))
    except (ValueError, OSError) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
