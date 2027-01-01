"""Research-only segment-local poses alongside the unchanged frozen RGB-D chain.

A tracking break does not invent a global anchor. Each subsequent independently
tracked segment has a local origin; missing rows have neither pose. The frozen
chain supplies all timing/factor/segment decisions and original anchor poses.
No relocalization, gap filling, global alignment or app integration.
"""

from tools.reconstruction.rgbd_chain import GAP_NS, compose_chain
from tools.reconstruction.stereo_vo import rigid


def compose_segments(native_rows, estimate, *, gap_ns=GAP_NS):
    """Call each original adjacent estimator once, retaining its rigid factors."""
    import numpy as np

    factors = {}

    def record(previous, current):
        transform = estimate(previous, current)
        if transform is None:
            return None
        transform = rigid(transform).copy()
        factors[current["rgb_ns"]] = transform
        return transform

    rows = compose_chain(native_rows, record, gap_ns=gap_ns)
    segment = None
    origin = None
    pose = None
    for row in rows:
        row["camera_to_segment"] = None
        row["segment_origin_rgb_ns"] = None
        if row["segment"] is None:
            continue
        if row["segment"] != segment:
            segment = row["segment"]
            origin = row["rgb_ns"]
            pose = np.eye(4)
        else:
            pose = pose @ np.linalg.inv(factors.pop(row["rgb_ns"]))
        row["camera_to_segment"] = pose.tolist()
        row["segment_origin_rgb_ns"] = origin
    if factors:
        raise ValueError("Unused successful adjacent factor")
    return rows
