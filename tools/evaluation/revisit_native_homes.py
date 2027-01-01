"""No-harm test of revisit correction on native-rate rendered homes (#239).

Each home is rendered at 30 Hz with ideal depth. `lock` hashes the rendered sources, which
are too large to keep. `predict` renders them again, refuses any difference and runs odometry, recognizer and
graph on the written pictures alone. `score` takes its published hash and then uses the
truth. Every limit has to hold for every home, because there is little drift to correct.
"""

import json
import tempfile
from contextlib import contextmanager

from tools.evaluation import (
    fixture,
    revisit_homes,
    revisit_native_render,
    revisit_score,
    revisit_walls,
)
from tools.reconstruction import revisit, revisit_graph, rgbd_export, rgbd_synthetic


def camera(stress):
    return "walking" if stress else "walking-revisit"


@contextmanager
def rendered(root, item):
    """A temporary native-rate source and its hash, which covers every picture."""
    import cv2

    cv2.setNumThreads(1)
    root.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".native-", dir=root) as temp:
        source = f"{temp}/source"
        revisit_native_render.write_input(source, layout=item[0], camera=camera(item[1]))
        yield source, rgbd_export.digest(f"{source}/source.json")


def lock_home(root, item):
    with rendered(root, item) as (_, source_sha):
        return source_sha


def predict_home(root, inputs, item):
    layout = item[0]
    with rendered(root, item) as (source, source_sha):
        if source_sha != inputs[layout]:
            raise ValueError("Home differs from the locked one")
        manifest = rgbd_synthetic.export(
            source, source_sha, root / layout, revisit_native_render.sequence(layout)
        )
    manifest_sha = rgbd_export.digest(root / layout / "manifest.json")
    frames, times, path, _ = revisit.read_export(root / layout, manifest_sha)
    found = revisit.recognize(frames, times, path)
    return [
        dict(
            layout=layout,
            seed=None,
            source_sha256=source_sha,
            native_sha256=manifest["native_report_sha256"],
            manifest_sha256=manifest_sha,
            baseline=path,
            recognition=found,
            graph=revisit_graph.solve_graph(path, times, found["pairs"], revisit_homes.SCALES),
        )
    ]


def score_home(root, inputs, rows, item):
    import cv2
    import numpy as np

    layout, stress = item
    (row,) = (r for r in rows if r["layout"] == layout)
    manifest = json.loads(
        revisit.checked_bytes(root / layout / "manifest.json", row["manifest_sha256"])
    )
    keys, path, graph = manifest["keyframes"], row["baseline"], row["graph"]
    if row["source_sha256"] != inputs[layout] or [k["camera_to_anchor"] for k in keys] != path:
        raise ValueError("Prediction belongs to another home or path")
    fx, fy, cx, cy = manifest["calibration"]["intrinsics_fx_fy_cx_cy"]
    unit, intrinsics = manifest["calibration"]["depth_unit_m"], dict(fx=fx, fy=fy, cx=cx, cy=cy)

    def depth(key):
        data = revisit.checked_bytes(root / layout / key["depth_file"], key["depth_sha256"])
        return cv2.imdecode(np.frombuffer(data, np.uint8), cv2.IMREAD_UNCHANGED) * unit

    truth = {
        t: np.array(fixture.pose(*pose)[1], dtype=float)
        for t, *pose in revisit_native_render.schedule(layout, camera(stress))
    }
    score = revisit_score.evaluate(
        list(truth),
        keys,
        path,
        graph["poses"],
        row["recognition"]["pairs"],
        graph["selected"],
        truth.get,
    )
    definition = fixture.layout_definition(layout)
    walls = revisit_walls.compare(
        definition["walls_xz_m"],
        definition["doors_xz_m"],
        [(depth(key), intrinsics) for key in keys],
        path,
        graph["poses"],
        truth[keys[0]["rgb_ns"]],
    )
    return [
        dict(
            layout=layout,
            seed=None,
            status=graph["status"],
            unchanged=graph["poses"] == path,
            score=score,
            walls=walls,
            limits=revisit_homes.limits(score, walls),
        )
    ]


def summary(rows, split):
    """Declared before the held-out run: see protocol version 3, Test C, on #239."""
    revisit_homes.check_roster(rows, split, (None,))
    stress, failed, strict = revisit_homes.roster(split), {}, {}
    for row in rows:
        limits = dict(row["limits"])
        if stress[row["layout"]]:
            applied = row["score"]["revisit_verdict"]["applied"]
            limits = dict(
                no_false_match=limits["no_false_match"],
                unchanged=row["unchanged"] and not any(applied.values()),
            )
        missed = [name for name, ok in limits.items() if not ok]
        if missed:
            strict[row["layout"]] = missed
        if set(missed) - {"each_piece"}:
            failed[row["layout"]] = missed
    return dict(
        split=split,
        corrected=sum(not row["unchanged"] for row in rows),
        failures=failed,
        passed=not failed,
        # Version 2 also limits every single 2 m piece; no part of `passed`.
        strict_failures=strict,
    )


if __name__ == "__main__":
    revisit_homes.run(
        __doc__,
        lock_home,
        predict_home,
        score_home,
        summary,
        seeds=(None,),
        modules=(revisit_native_render, rgbd_synthetic),
    )
