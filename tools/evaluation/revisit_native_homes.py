"""No-harm test of revisit correction on native-rate rendered homes (#239).

Each home is rendered at 30 Hz with ideal depth. `lock` hashes the rendered sources, which
are too large to keep. `predict` renders them again, refuses any difference, and runs
odometry, recognizer and graph on the written pictures alone. Everything except the native
pictures stays in the directory of the home. `score` checks that whole chain and only then
uses the truth. Every limit has to hold for every home, because there is little drift.
"""

import json
import shutil
import tempfile
from contextlib import contextmanager
from dataclasses import asdict

from tools.evaluation import (
    fixture,
    revisit_homes,
    revisit_native_render,
    revisit_score,
    revisit_walls,
)
from tools.reconstruction import revisit, revisit_run, rgbd_export, rgbd_odometry, rgbd_synthetic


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
        rgbd_synthetic.export(
            source, source_sha, root / layout, revisit_native_render.sequence(layout)
        )
        shutil.copyfile(f"{source}/source.json", root / layout / "source.json")
    home, locked = root / layout, dict(layout=layout, seed=None, source_sha256=source_sha)

    def write(name, data):
        locked[f"{name}_sha256"] = save(home / f"{name}.json", data)

    locked["manifest_sha256"] = rgbd_export.digest(home / "manifest.json")
    frames, times, path, provenance = revisit.read_export(home, locked["manifest_sha256"])
    write("revisits", revisit.recognize(frames, times, path) | dict(source=provenance))
    write("settings", asdict(revisit_homes.SCALES))
    write("graph", revisit_run.run(*chain(home, locked)))
    return [locked]


def save(path, data):
    """Compact JSON, the format of the signed settings file."""
    path.write_text(json.dumps(data, separators=(",", ":")) + "\n")
    return rgbd_export.digest(path)


def chain(home, locked):
    """Arguments of `revisit_run.run`."""
    return (
        home,
        locked["manifest_sha256"],
        home / "revisits.json",
        locked["revisits_sha256"],
        home / "settings.json",
        locked["settings_sha256"],
    )


def checked_home(root, item, source_sha, row):
    """Rebuild and compare every step from the locked source to the graph, without truth."""
    layout, stress = item
    home, sequence = root / layout, revisit_native_render.sequence(layout)
    if row["source_sha256"] != source_sha:
        raise ValueError("Prediction belongs to another home")
    _, indexes, hashes = rgbd_synthetic.checked_source(home, source_sha, sequence, pictures=False)
    if list(indexes["rgb"]) != [
        t for t, *_ in revisit_native_render.schedule(layout, camera(stress))
    ]:
        raise ValueError("Source has another schedule than this home")
    _, manifest_sha, revisits, revisits_sha, settings, _ = chain(home, row)
    settings_sha = revisit_score.V3_A_SETTINGS_SHA
    revisit.checked_bytes(settings, settings_sha)
    verified = revisit_run.verified_input(home, manifest_sha, revisits, revisits_sha)
    if verified["limits"] != json.loads(json.dumps(revisit.LIMITS)):
        raise ValueError("Recognizer used other limits")
    manifest = json.loads(revisit.checked_bytes(home / "manifest.json", manifest_sha))
    native = json.loads(revisit.checked_bytes(home / "native.json", verified["native_sha"]))
    if (
        (manifest["sequence"], manifest["source_sha256"]) != (sequence, source_sha)
        or [n["rgb_ns"] for n in native] != list(indexes["rgb"])
        or any(
            n[key] != value
            for n in native + manifest["keyframes"]
            for key, value in rgbd_export.frame_fields(n, indexes, hashes).items()
        )
    ):
        raise ValueError("Export differs from its locked source")
    graph = json.loads(revisit.checked_bytes(home / "graph.json", row["graph_sha256"]))
    revisit_score.verify_candidate(
        verified, graph, manifest_sha, revisits_sha, revisit_homes.SCALES, settings_sha
    )
    return manifest, verified, graph["result"]


def score_home(root, inputs, rows, item):
    import cv2
    import numpy as np

    layout, stress = item
    (row,) = (r for r in rows if r["layout"] == layout)
    manifest, verified, graph = checked_home(root, item, inputs[layout], row)
    keys, path = manifest["keyframes"], verified["poses"]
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
        list(truth), keys, path, graph["poses"], verified["pairs"], graph["selected"], truth.get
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
        modules=(revisit_native_render, revisit_run, rgbd_synthetic, rgbd_export, rgbd_odometry),
    )
