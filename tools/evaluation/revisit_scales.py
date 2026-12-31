"""Development-only covariance diagnostics on the pinned loop-free TUM fr1 chain (#239).

No loop measurements, graph optimization, trajectory fit, or held-out reference.
"""

import argparse
import json
from pathlib import Path

from tools.evaluation import rgbd_dev_score
from tools.reconstruction import revisit, revisit_graph, rgbd_export
from tools.reconstruction.stereo_vo import rigid

BLOCKS = (1, 2, 5, 20, 30, 40)


def diagnose(keys, at):
    """Fixed non-overlapping scheduled-key intervals, actual elapsed RGB times.

    Use right-local tangent error log(Z_est^-1 Z_ref), normalized by sqrt(dt).
    Pooled RMS includes the systematic component (not demeaned). Blocks are
    anchored at key zero; missing endpoints remain explicit, with no interpolation
    of estimated poses. Intermediate missing keys may be skipped only because the
    caller separately validated the intact native chain.
    """
    import numpy as np

    times = [r["rgb_ns"] for r in keys]
    poses = [None if r["camera_to_anchor"] is None else rigid(r["camera_to_anchor"]) for r in keys]
    refs = [None if t is None else at(t) for t in times]
    refs = [None if p is None else rigid(p) for p in refs]

    def error(i, j):
        if any(p is None for p in (poses[i], poses[j], refs[i], refs[j])):
            return None
        dt = (times[j] - times[i]) / 1e9
        if dt <= 0:
            raise ValueError("Nonpositive interval duration")
        estimate = np.linalg.inv(poses[i]) @ poses[j]
        truth = np.linalg.inv(refs[i]) @ refs[j]
        tangent = revisit_graph.log_se3(np.linalg.inv(estimate) @ truth)
        return dt, tangent

    local = [error(i, i + 1) for i in range(len(keys) - 1)]
    vectors = [xi / np.sqrt(dt) for item in local if item is not None for dt, xi in [item]]
    if not vectors:
        raise ValueError("No scored local interval")
    values = np.asarray(vectors)
    axis_rms = np.sqrt(np.mean(values**2, axis=0))
    translation = float(np.sqrt(np.mean(values[:, :3] ** 2)))
    rotation = float(np.sqrt(np.mean(values[:, 3:] ** 2)))
    mean = np.mean(values, axis=0)
    # Adjacent residuals only (never across an unscored interval).
    adjacent = [
        (a[1] / np.sqrt(a[0]), b[1] / np.sqrt(b[0]))
        for a, b in zip(local, local[1:])
        if a is not None and b is not None
    ]
    corr = [None] * 6
    if len(adjacent) >= 2:
        left, right = np.asarray(adjacent).transpose(1, 0, 2)
        for k in range(6):
            if np.std(left[:, k]) > 1e-12 and np.std(right[:, k]) > 1e-12:
                corr[k] = float(np.corrcoef(left[:, k], right[:, k])[0, 1])

    sigma = np.array([translation] * 3 + [rotation] * 3)
    blocks = {}
    for size in BLOCKS:
        rows = []
        for i in range(0, len(keys) - size, size):
            j = i + size
            row = dict(
                first=i,
                last=j,
                dt_s=None,
                tangent=None,
                predicted_translation_rms_m=None,
                predicted_rotation_rms_rad=None,
                normalized_energy=None,
            )
            rows.append(row)
            found = error(i, j)
            if found is None:
                continue
            dt, tangent = found
            known = [k for k in range(i, j + 1) if poses[k] is not None]
            covariance = np.zeros((6, 6))
            for a, b in zip(known, known[1:]):
                z = np.linalg.inv(poses[a]) @ poses[b]
                adj = revisit_graph.adjoint(np.linalg.inv(z))
                edge_dt = (times[b] - times[a]) / 1e9
                covariance = adj @ covariance @ adj.T + np.diag(sigma**2 * edge_dt)
            # Norm RMS (sqrt(trace)), not per-axis sigma. Singular covariance is
            # reported without normalized energy instead of inventing a noise floor.
            row.update(
                dt_s=dt,
                tangent=tangent.tolist(),
                predicted_translation_rms_m=float(np.sqrt(np.trace(covariance[:3, :3]))),
                predicted_rotation_rms_rad=float(np.sqrt(np.trace(covariance[3:, 3:]))),
                normalized_energy=(
                    float(tangent @ np.linalg.solve(covariance, tangent))
                    if translation > 0 and rotation > 0
                    else None
                ),
            )
        blocks[str(size)] = dict(
            scheduled_blocks=len(rows),
            scored=sum(r["tangent"] is not None for r in rows),
            rows=rows,
        )
    return dict(
        local=dict(
            scheduled_intervals=len(local),
            scored=len(values),
            normalized_axis_rms=axis_rms.tolist(),
            normalized_axis_mean=mean.tolist(),
            adjacent_pairs=len(adjacent),
            centered_lag1=corr,
            local_translation_m_per_sqrt_s=translation,
            local_rotation_rad_per_sqrt_s=rotation,
        ),
        blocks=blocks,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("export", type=Path)
    parser.add_argument("reference", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    revision = rgbd_export.tools_revision(
        __file__, revisit_graph.__file__, revisit.__file__, rgbd_dev_score.__file__
    )
    manifest = json.loads(
        rgbd_dev_score.pinned_bytes(args.export / "manifest.json", rgbd_dev_score.MANIFEST_SHA)
    )
    native = json.loads(
        rgbd_dev_score.pinned_bytes(args.export / "native.json", rgbd_dev_score.NATIVE_SHA)
    )
    keys = manifest["keyframes"]
    revisit.check_chain(native, keys)
    times, poses = rgbd_dev_score.reference_rows(
        rgbd_dev_score.pinned_bytes(args.reference, rgbd_dev_score.REFERENCE_SHA)
    )
    result = diagnose(keys, lambda t: rgbd_dev_score.reference_at(times, poses, t))
    result.update(
        manifest_sha256=rgbd_dev_score.MANIFEST_SHA,
        native_sha256=rgbd_dev_score.NATIVE_SHA,
        reference_sha256=rgbd_dev_score.REFERENCE_SHA,
        tools_commit=revision,
        implementation_sha256=rgbd_export.digest(__file__),
    )
    with args.output.open("x", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, allow_nan=False)
        stream.write("\n")


if __name__ == "__main__":
    main()
