"""Resumable runner for the fixed, development-only oracle in #370.

Same graph calls, inputs and wall scorer; atomic per-count records survive
executor interruptions. No score until every predeclared graph is present.
Only scheduling/checkpointing differs. Do not mix different code, dependency
versions or source geometry in one checkpoint directory.
"""

import argparse
import hashlib
import json
import os
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

from tools.evaluation import multi_return_oracle as oracle


def fingerprint():
    import numpy as np
    import scipy

    modules = (
        oracle,
        oracle.fixture,
        oracle.multi_return_routes,
        oracle.revisit_homes,
        oracle.revisit_graph,
        oracle.revisit_native_render,
        oracle.revisit_walls,
        oracle.wall_faces,
    )
    return dict(
        protocol="fixed-oracle-370",
        numpy=np.__version__,
        scipy=scipy.__version__,
        code={
            Path(m.__file__).name: hashlib.sha256(Path(m.__file__).read_bytes()).hexdigest()
            for m in modules
        },
    )


def write_record(path, value):
    """Atomic final file, never interpret a temporary file as complete."""
    if path.exists():
        raise FileExistsError(path)
    envelope = dict(payload=value, sha256=oracle.digest(value))
    temporary = path.with_suffix(f".{os.getpid()}.tmp")
    temporary.write_text(json.dumps(envelope, sort_keys=True, allow_nan=False))
    temporary.replace(path)


def read_record(path, identity):
    value = json.loads(path.read_text())
    payload = value["payload"]
    if value["sha256"] != oracle.digest(payload) or payload["identity"] != identity:
        raise ValueError(f"Checkpoint mismatch: {path}")
    return payload


def inputs(seed, drift_seed):
    import numpy as np

    if (
        seed not in oracle.multi_return_routes.DEVELOPMENT_SEEDS
        or drift_seed not in oracle.DRIFT_SEEDS
    ):
        raise ValueError("Not a declared development walk")
    keys, designated = oracle.multi_return_routes.route(seed, 4)
    truth = [np.asarray(oracle.fixture.pose(*pose)[1]) for pose in keys]
    baseline = oracle.revisit_homes.drift(truth, [seed, drift_seed])
    pairs = oracle.exact_pairs(truth, designated)
    return keys, truth, baseline, pairs


def graph_checkpoint(root, seed, drift_seed, count):
    if count not in oracle.COUNTS:
        raise ValueError("Not a declared factor count")
    _, _, baseline, pairs = inputs(seed, drift_seed)
    identity = dict(
        run=fingerprint(),
        seed=seed,
        drift_seed=drift_seed,
        count=count,
        baseline_sha256=oracle.digest(baseline),
        oracle_pairs_sha256=oracle.digest(pairs),
    )
    path = root / f"{seed}-{drift_seed}-{count}.json"
    if path.exists():
        return read_record(path, identity)
    times = [oracle.SECOND * (i + 1) for i in range(len(baseline))]
    graph = oracle.revisit_graph.solve_graph(
        baseline, times, pairs[:count], oracle.revisit_homes.SCALES
    )
    payload = dict(identity=identity, graph=graph)
    write_record(path, payload)
    return payload


def graph_job(job):
    root, seed, drift_seed, count = job
    result = graph_checkpoint(root, seed, drift_seed, count)
    return seed, drift_seed, count, result["graph"]["status"], oracle.digest(result)


def roster(root):
    return [
        (root, seed, drift_seed, count)
        for seed in oracle.multi_return_routes.DEVELOPMENT_SEEDS
        for drift_seed in oracle.DRIFT_SEEDS
        for count in oracle.COUNTS
    ]


def verified_predictions(root):
    """Require the full roster before rendering or scoring any home."""
    by_home = {}
    for _, seed, drift_seed, _ in roster(root)[:: len(oracle.COUNTS)]:
        keys, truth, baseline, pairs = inputs(seed, drift_seed)
        runs = []
        for count in oracle.COUNTS:
            path = root / f"{seed}-{drift_seed}-{count}.json"
            identity = dict(
                run=fingerprint(),
                seed=seed,
                drift_seed=drift_seed,
                count=count,
                baseline_sha256=oracle.digest(baseline),
                oracle_pairs_sha256=oracle.digest(pairs),
            )
            runs.append(dict(count=count, graph=read_record(path, identity)["graph"]))
        p = dict(seed=seed, drift_seed=drift_seed, baseline=baseline, oracle_pairs=pairs, runs=runs)
        by_home.setdefault(seed, []).append((p, oracle.digest(p)))
    return by_home


def score_job(job):
    root, seed, predictions = job
    keys, _ = oracle.multi_return_routes.route(seed, 4)
    import numpy as np

    truth = [np.asarray(oracle.fixture.pose(*pose)[1]) for pose in keys]
    truth_path = oracle.relative_path(truth)
    definition = oracle.fixture.layout_definition(f"random-{seed}")
    path = root / f"{seed}-scores.json"
    identity = dict(run=fingerprint(), seed=seed, prediction_sha256=[sha for _, sha in predictions])
    if path.exists():
        return seed, oracle.digest(read_record(path, identity))
    pictures, depth_sha = oracle.render_depth(seed, keys)
    rows = []
    for p, sha in predictions:
        if oracle.digest(p) != sha:
            raise ValueError("Oracle prediction changed")
        baseline = p["baseline"]
        scores = [
            dict(
                count=n["count"],
                graph_status=n["graph"]["status"],
                factors=n["graph"]["selected"],
                **oracle.quality(
                    definition, truth[0], truth_path, pictures, baseline, n["graph"]["poses"]
                ),
            )
            for n in p["runs"]
        ]
        rows.append(
            dict(
                prediction_sha256=sha,
                prediction=p,
                scores=scores,
                true_path_ceiling=oracle.quality(
                    definition, truth[0], truth_path, pictures, baseline, truth_path
                ),
            )
        )
    value = dict(
        identity=identity,
        rows=rows,
        ordered_depth_sha256=depth_sha,
        schedule_sha256=oracle.digest(oracle.multi_return_routes.record(seed, 4)),
    )
    write_record(path, value)
    return seed, oracle.digest(value)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=("graph", "score"))
    parser.add_argument("--directory", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=1)
    args = parser.parse_args()
    if not 1 <= args.workers <= 9:
        parser.error("Expected 1–9 workers")
    args.directory.mkdir(parents=True, exist_ok=True)
    if args.phase == "graph":
        jobs, fn = roster(args.directory), graph_job
    else:
        ready = verified_predictions(args.directory)
        jobs, fn = [(args.directory, seed, rows) for seed, rows in ready.items()], score_job
    with ProcessPoolExecutor(max_workers=args.workers) as pool:
        for record in pool.map(fn, jobs):
            print(record, flush=True)


if __name__ == "__main__":
    main()
