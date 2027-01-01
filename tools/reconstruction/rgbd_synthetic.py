"""Loop-free RGB-D odometry for one native-rate synthetic sequence.

The estimator reads only the hash-locked source manifest and registered PNGs.
No scene, camera trajectory, reference poses or reference-derived factors.
"""

import argparse
import json
import shutil
import tempfile
from functools import lru_cache
from pathlib import Path

from tools.reconstruction import revisit, rgbd_chain, rgbd_export, rgbd_odometry


def checked_source(directory, source_sha, sequence, pictures=True):
    """Without pictures, only what the manifest says about them is checked."""
    directory = Path(directory)
    source = json.loads(revisit.checked_bytes(directory / "source.json", source_sha))
    calibration, calibration_sha = rgbd_chain.calibration(sequence)
    if (
        source["schema_version"] != 1
        or source["sequence"] != sequence
        or source["fps"] != 30
        or source["calibration"] != calibration
        or source["calibration_sha256"] != calibration_sha
    ):
        raise ValueError("Unexpected synthetic source or calibration")
    frames = source["frames"]
    times = rgbd_chain.timestamps(row["timestamp_ns"] for row in frames)
    if (
        len(times) < 31
        or len(times) % 30 != 1
        or any(t != 10**9 + i * 10**9 // 30 for i, t in enumerate(times))
    ):
        raise ValueError("Incomplete or reordered native schedule")
    indexes, hashes = {"rgb": {}, "depth": {}}, {}
    for row in frames:
        t = row["timestamp_ns"]
        for kind in indexes:
            name = f"{kind}/{t // 10**9}.{t % 10**9:09d}.png"
            if row[f"{kind}_file"] != name:
                raise ValueError("Picture filename differs from native time")
            if pictures:
                payload = revisit.checked_bytes(directory / name, row[f"{kind}_sha256"])
                if not payload.startswith(b"\x89PNG\r\n\x1a\n"):
                    raise ValueError("Expected PNG source")
            indexes[kind][t] = name
            hashes[name] = row[f"{kind}_sha256"]
    return source, indexes, hashes


def export(directory, source_sha, output, sequence="synthetic-11000"):
    import cv2
    import numpy as np

    directory, output = Path(directory), Path(output)
    if output.exists():
        raise FileExistsError("Export output already exists")
    revision = rgbd_export.tools_revision(__file__, revisit.__file__)
    cv2.setNumThreads(1)
    source, indexes, hashes = checked_source(directory, source_sha, sequence)
    calibration, calibration_sha = rgbd_chain.calibration(sequence)

    @lru_cache(maxsize=2)
    def load(rgb_ns, depth_ns):
        arrays = []
        for kind, stamp, flags, dtype in (
            ("rgb", rgb_ns, cv2.IMREAD_GRAYSCALE, np.uint8),
            ("depth", depth_ns, cv2.IMREAD_UNCHANGED, np.uint16),
        ):
            name = indexes[kind][stamp]
            data = revisit.checked_bytes(directory / name, hashes[name])
            array = cv2.imdecode(np.frombuffer(data, np.uint8), flags)
            if (
                array is None
                or array.shape != tuple(calibration["size"][::-1])
                or array.dtype != dtype
            ):
                raise ValueError("Wrong native image size or type")
            arrays.append(array)
        return arrays

    def estimate(a, b):
        ar, ad = load(a["rgb_ns"], a["depth_ns"])
        br, bd = load(b["rgb_ns"], b["depth_ns"])
        return rgbd_odometry.adjacent_factor(ar, br, ad, bd, calibration)

    rows = rgbd_export.native_report(indexes["rgb"], indexes["depth"], estimate)
    keys = rgbd_chain.keyframe_chain(
        rows, rgbd_chain.pairs(indexes["rgb"], indexes["depth"], keyframes=True)
    )
    for row in rows + keys:
        row.update(rgbd_export.frame_fields(row, indexes, hashes))
    revisit.check_chain(rows, keys)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".synthetic-export-", dir=output.parent) as stage:
        publish = Path(stage) / "result"
        publish.mkdir()
        for kind in indexes:
            (publish / kind).mkdir()
        for row in keys:
            for kind in indexes:
                name = row[f"{kind}_file"]
                shutil.copyfile(directory / name, publish / name)
                if rgbd_export.digest(publish / name) != hashes[name]:
                    raise ValueError("Source changed during keyframe copy")
        (publish / "native.json").write_text(json.dumps(rows, indent=2, allow_nan=False) + "\n")
        manifest = dict(
            schema_version=1,
            sequence=sequence,
            source_sha256=source_sha,
            tools_commit=revision,
            calibration=calibration,
            calibration_sha256=calibration_sha,
            native_report_sha256=rgbd_export.digest(publish / "native.json"),
            native_report="native.json",
            keyframes=keys,
            source_renderer_sha256=source["renderer_sha256"],
            numpy_version=np.__version__,
            opencv_version=cv2.__version__,
            implementation_sha256={
                Path(m.__file__).name: rgbd_export.digest(m.__file__)
                for m in (rgbd_chain, rgbd_odometry, rgbd_export, revisit)
            }
            | {Path(__file__).name: rgbd_export.digest(__file__)},
        )
        (publish / "manifest.json").write_text(
            json.dumps(manifest, indent=2, allow_nan=False) + "\n"
        )
        revisit.checked_bytes(directory / "source.json", source_sha)
        if output.exists():
            raise FileExistsError("Export output appeared during processing")
        publish.rename(output)
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("source_sha256")
    parser.add_argument("output", type=Path)
    parser.add_argument("--sequence", default="synthetic-11000")
    args = parser.parse_args()
    manifest = export(args.source, args.source_sha256, args.output, args.sequence)
    print(len(manifest["keyframes"]), rgbd_export.digest(args.output / "manifest.json"))


if __name__ == "__main__":
    main()
