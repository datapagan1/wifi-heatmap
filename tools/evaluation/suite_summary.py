"""Summarize complete predeclared synthetic split scores without pooling homes."""

import argparse
import json
import math
import re
from pathlib import Path
import statistics

from tools.evaluation.homes import DEVELOPMENT_SEEDS, HELDOUT_SEEDS, VERSION, random_definition


def collect(records, split):
    seeds = (
        DEVELOPMENT_SEEDS
        if split == "development"
        else HELDOUT_SEEDS
        if split == "heldout"
        else None
    )
    if seeds is None:
        raise ValueError("Invalid benchmark split")
    expected = {f"random-{seed}" for seed in seeds}
    result = {}
    condition = None
    for row in records:
        layout = row["layout"]
        if layout not in expected or layout in result:
            raise ValueError("Unknown or duplicate home in selected split")
        current = dict(row["condition"])
        current.setdefault("sampling_profile", "distributed")
        current.setdefault("illumination_profile", "directional")
        current.setdefault("camera_profile", "stations")
        current.setdefault("texture_profile", "checker")
        if current["camera_profile"] not in ("stations", "walking") or current[
            "texture_profile"
        ] not in ("checker", "material"):
            raise ValueError("Invalid fixture condition")
        if current["texture_profile"] == "material" and not current["textured"]:
            raise ValueError("Material profile requires texture")
        if set(current) != {
            "width",
            "height",
            "furnished",
            "textured",
            "flat",
            "generator_version",
            "split",
            "sampling_profile",
            "illumination_profile",
            "camera_profile",
            "texture_profile",
        }:
            raise ValueError("Invalid fixture condition")
        if re.fullmatch(r"[0-9a-f]{64}", row["fixture_sha256"]) is None:
            raise ValueError("Invalid fixture digest")
        if current["split"] != split or current["generator_version"] != VERSION:
            raise ValueError("Wrong split/generator version")
        if condition is None:
            condition = current
        if current != condition:
            raise ValueError("Mixed render conditions")
        result[layout] = row
    if set(result) != expected:
        raise ValueError("Incomplete predeclared split")
    thicknesses = [result[f"random-{s}"]["partition_thickness_m"] for s in seeds]
    defaults = [random_definition(s)["default_thickness_m"] for s in seeds]
    if not all(math.isfinite(t) and 0 <= t <= 1 for t in thicknesses):
        raise ValueError("Invalid partition thickness")
    if thicknesses != defaults and len(set(thicknesses)) != 1:
        raise ValueError("Mixed unplanned partition-thickness settings")
    return condition, result


def describe(values, higher_better=True):
    checked = [(home, v) for home, v in values if v is not None]
    if not all(math.isfinite(v) for _, v in checked):
        raise ValueError("Nonfinite metric")
    worst = (
        min(checked, key=lambda x: x[1])
        if higher_better and checked
        else (max(checked, key=lambda x: x[1]) if checked else (None, None))
    )
    return dict(
        defined=len(checked),
        undefined=len(values) - len(checked),
        median=statistics.median(v for _, v in checked) if checked else None,
        worst_home=worst[0],
        worst_value=worst[1],
    )


def summarize(split, surfaces, plans=None):
    condition, homes = collect(surfaces, split)
    metric_settings = None
    per_home = {}
    for layout, row in sorted(homes.items()):
        settings = (row["sample_voxel_m"], tuple(s["threshold_m"] for s in row["thresholds"]))
        if not settings[1] or not all(
            math.isfinite(x) and x > 0 for x in (settings[0], *settings[1])
        ):
            raise ValueError("Invalid surface scoring settings")
        if metric_settings is None:
            metric_settings = settings
        if metric_settings != settings:
            raise ValueError("Mixed surface scoring settings")
        per_home[layout] = dict(
            fixture_sha256=row["fixture_sha256"],
            partition_thickness_m=row["partition_thickness_m"],
            surface=[
                dict(
                    threshold_m=t["threshold_m"],
                    precision=t["precision"]["fraction"],
                    visible_coverage=t["visible_coverage"]["fraction"],
                )
                for t in row["thresholds"]
            ],
        )
    surface_summary = []
    for i, threshold in enumerate(metric_settings[1]):
        surface_summary.append(
            dict(
                threshold_m=threshold,
                precision=describe(
                    [(k, v["surface"][i]["precision"]) for k, v in per_home.items()]
                ),
                visible_coverage=describe(
                    [(k, v["surface"][i]["visible_coverage"]) for k, v in per_home.items()]
                ),
            )
        )
    plan_summary = None
    if plans is not None:
        plan_condition, plan_homes = collect(plans, split)
        if plan_condition != condition:
            raise ValueError("Plan/surface conditions differ")
        plan_settings = None
        for layout, p in sorted(plan_homes.items()):
            if (
                per_home[layout]["fixture_sha256"] != p["fixture_sha256"]
                or per_home[layout]["partition_thickness_m"] != p["partition_thickness_m"]
            ):
                raise ValueError("Plan/surface fixtures differ")
            settings = (p["tolerance_m"], p["angle_tolerance_deg"], p["sample_spacing_m"])
            if plan_settings is None:
                plan_settings = settings
            if settings != plan_settings:
                raise ValueError("Mixed plan scoring settings")
            per_home[layout]["plan"] = dict(
                wall_precision=p["wall_precision"]["fraction"],
                wall_recall=p["wall_recall"]["fraction"],
                length_ratio=p["predicted_to_truth_length_ratio"],
                excess_wall_length_m=p["excess_wall_length_m"],
                door_precision=p["doors"]["precision"],
                door_recall=p["doors"]["recall"],
                obstructed_openings=sum(o["any_crossing"] for o in p["opening_obstruction"]),
                worst_opening_covered_fraction=max(
                    (o["interior_covered_fraction"] for o in p["opening_obstruction"]), default=None
                ),
                path_crossings=p["path_crossing_walls"],
            )
        higher = ("wall_precision", "wall_recall", "door_precision", "door_recall")
        lower = (
            "excess_wall_length_m",
            "obstructed_openings",
            "worst_opening_covered_fraction",
            "path_crossings",
        )
        plan_summary = {
            k: describe([(h, v["plan"][k]) for h, v in per_home.items()], k in higher)
            for k in higher + lower
        }
        # A low ratio is also bad; report deviation from one, in addition to raw per-home ratio.
        plan_summary["absolute_length_ratio_error"] = describe(
            [
                (
                    h,
                    None
                    if v["plan"]["length_ratio"] is None
                    else abs(v["plan"]["length_ratio"] - 1),
                )
                for h, v in per_home.items()
            ],
            False,
        )
    return dict(
        split=split,
        condition=condition,
        homes=per_home,
        surface_summary=surface_summary,
        plan_summary=plan_summary,
        aggregation="per-home median and worst; no pooled samples",
        caveat="Inputs, engine settings, pose solutions and model weights must be separately recorded/frozen.",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--split", choices=("development", "heldout"), required=True)
    parser.add_argument("--surface", type=Path, nargs="+", required=True)
    parser.add_argument("--plan", type=Path, nargs="+")
    args = parser.parse_args()
    surfaces = [json.loads(path.read_text()) for path in args.surface]
    plans = None if args.plan is None else [json.loads(path.read_text()) for path in args.plan]
    print(json.dumps(summarize(args.split, surfaces, plans), indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
