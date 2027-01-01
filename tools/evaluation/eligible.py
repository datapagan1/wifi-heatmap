"""Which simulated walks really come back? The list for the next #239 test, from truth only.

Made and hashed before any method runs and never shown to one. Two pictures at least 20 s
apart are a revisit when each shows at least 60% of the other. A point of the pixel grid is
shared if its true depth, its depth seen from the other camera and the true depth at the
nearest pixel there all lie strictly within 0.6-6 m and the last two differ by less than
5 cm. All grid points are the denominator, so far and hidden points count as not shared.
60% comes from the used v3 homes (#239): clean renders, not phone pictures.
"""

import argparse
import hashlib
import json
import sys
from pathlib import Path

from tools.evaluation import fixture
from tools.evaluation.revisit_homes import RENDERED
from tools.reconstruction.stereo_vo import rigid

OVERLAP, APART_NS = 0.6, 20_000_000_000
RANGE_M, AGREE_M, STEP, FIRST = (0.6, 6.0), 0.05, 12, 6  # grid: pixels 6, 18, 30, ...


def overlap(depth_a, depth_b, a_from_b, k):
    """Smaller share of the two directions; a_from_b is b's camera in a's frame."""
    import numpy as np

    height, width = depth_a.shape
    v, u = (x.ravel() for x in np.mgrid[FIRST:height:STEP, FIRST:width:STEP])

    def valid(z):
        return (z > RANGE_M[0]) & (z < RANGE_M[1])

    def share(source, target, target_from_source):
        z = source[v, u]
        points = np.column_stack(((u - k[0][2]) / k[0][0] * z, (v - k[1][2]) / k[1][1] * z, z))
        points = points[valid(z)] @ target_from_source[:3, :3].T + target_from_source[:3, 3]
        x, y, z = points[valid(points[:, 2])].T
        x = np.rint(x / z * k[0][0] + k[0][2]).astype(int)
        y = np.rint(y / z * k[1][1] + k[1][2]).astype(int)
        inside = (x >= 0) & (x < width) & (y >= 0) & (y < height)
        seen = target[y[inside], x[inside]]
        return float((valid(seen) & (np.abs(seen - z[inside]) < AGREE_M)).sum() / len(v))

    b_from_a = np.linalg.inv(rigid(a_from_b))
    return min(share(depth_a, depth_b, b_from_a), share(depth_b, depth_a, rigid(a_from_b)))


def episodes(pairs, times_ns):
    """Pairs grouped into separate returns, for reporting only.

    Pairs less than 20 s from each other in both times are one return, also in a chain.
    Two returns may share their first picture, so they are not independent evidence.
    """
    groups = []
    for a, b in pairs:
        near = [
            g
            for g in groups
            if any(
                abs(times_ns[a] - times_ns[c]) < APART_NS
                and abs(times_ns[b] - times_ns[d]) < APART_NS
                for c, d in g
            )
        ]
        groups = [g for g in groups if g not in near] + [sum(near, []) + [(a, b)]]
    return sorted(sorted(g) for g in groups)


def eligible(directory):
    """True revisits of one home with a hash over its geometry and true depth."""
    import numpy as np

    directory = Path(directory)
    data = (directory / "fixture.json").read_bytes()
    digest, home = hashlib.sha256(data), json.loads(data)
    agreed = all(home[key] == value for key, value in RENDERED.items())
    if not agreed or home["camera_profile"] not in ("walking", "walking-revisit"):
        raise ValueError("Not a walk in the agreed rendering")
    fixture.validate_geometry(home)  # also every pose, and one picture per second
    depths = []
    for n, row in enumerate(home["frames"]):
        if row["files"]["depth"] != f"frame-{n:03d}.depth":
            raise ValueError("Unexpected depth name")
        data = (directory / row["files"]["depth"]).read_bytes()
        digest.update(data)
        depths.append(
            np.frombuffer(data, "<u2").reshape(home["height"], home["width"]).astype(float) / 1000
        )
    poses = [rigid(row["camera_to_anchor"]) for row in home["frames"]]
    times = [row["elapsed_ns"] for row in home["frames"]]
    c = home["frames"][0]["intrinsics"]
    if any(row["intrinsics"] != c for row in home["frames"]):
        raise ValueError("One camera expected")
    k = [[c["fx"], 0, c["cx"]], [0, c["fy"], c["cy"]], [0, 0, 1]]
    pairs = [
        (a, b)
        for b in range(len(poses))
        for a in range(b)
        if times[b] - times[a] >= APART_NS
        and overlap(depths[a], depths[b], np.linalg.inv(poses[a]) @ poses[b], k) >= OVERLAP
    ]
    return dict(
        layout=home["layout"],
        input_sha256=digest.hexdigest(),
        camera_profile=home["camera_profile"],
        eligible=bool(pairs),
        episodes=episodes(pairs, times),
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("homes", nargs="+", type=Path)
    homes = [eligible(path) for path in parser.parse_args().homes]
    if len({home["layout"] for home in homes}) < len(homes):
        raise ValueError("A home is listed twice")
    rule = dict(
        overlap=OVERLAP,
        apart_ns=APART_NS,
        range_m=RANGE_M,
        agree_m=AGREE_M,
        grid=[FIRST, STEP],
        pixel="nearest",
        code_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
    )
    text = json.dumps(dict(rule=rule, homes=homes), sort_keys=True, separators=(",", ":"))
    print(text)
    print(hashlib.sha256((text + "\n").encode()).hexdigest(), file=sys.stderr)


if __name__ == "__main__":
    main()
