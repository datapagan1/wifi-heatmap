"""Export a hash-locked public TUM RGB-D sequence for #239.

Read only the two registered-image indexes and original camera PNGs; no mocap
reference member is extracted or decoded. The original fr1 development lock
remains the default; nominated fr3 sequences require an explicit pinned lock.
"""

import argparse
import hashlib
import json
import re
import shutil
import subprocess
import tarfile
import tempfile
from functools import lru_cache
from pathlib import Path

from tools.reconstruction import rgbd_chain, rgbd_odometry, stereo_vo

ARCHIVE_SHA256 = "5ace47a1d2e53696bc939a84999293a04a7226958e848a609666691fd3cc38da"
ARCHIVE_BYTES = 782381450
PREFIX = "rgbd_dataset_freiburg1_room/"
INDEX_HASHES = {
    "rgb": "fe2f438ebe1b3d13a061e4db3b154df1136a82d95a723e4a6457b0e516c2451b",
    "depth": "86757dd3c8606f940477a353915ede7143811817b2288647414fe1459ed22c14",
}
MAX_MEMBER_BYTES = 8 * 1024 * 1024
FR3_SEQUENCES = tuple(rgbd_chain.V3_A_SOURCES)
V3_A_INDEX_LOCKS = {
    FR3_SEQUENCES[0]: (
        1483556251,
        "9bc53b49d65090bf7fe519123a7c1d0561c53672576d781a81b63088765c15dd",
        "7b45466238e892b8affac93f9201a75d6a679d6291f146a187fff2f3bb7e7b98",
    ),
    FR3_SEQUENCES[1]: (
        781054296,
        "57ba30b1a91beba86857813694b3852f289d8f454f923986c9128714b326b9d6",
        "29bc8cd24bda129bd39f6ab870fc460ff427493039149c1160cb9b35b7f1f06e",
    ),
    FR3_SEQUENCES[2]: (
        484772347,
        "d6f482f364798270d8903d4f8411d72410767e2d5257880c998e2f1eff1a120d",
        "08bd1b90d95dec5e8394f11ad7a18e62edce913a13345a4979de52964b5c737c",
    ),
}


def check_v3_a_lock(lock):
    sequence = lock["sequence"]
    if sequence not in V3_A_INDEX_LOCKS or lock.get("timing_protocol") != rgbd_chain.V3_A:
        raise ValueError("Unknown v3 A source policy")
    size, rgb_sha, depth_sha = V3_A_INDEX_LOCKS[sequence]
    _, _, nrgb, ndepth, keys, _ = rgbd_chain.V3_A_SOURCES[sequence]
    if (
        lock["archive_bytes"] != size
        or lock["index_sha256"] != {"rgb": rgb_sha, "depth": depth_sha}
        or lock["index_counts"] != {"rgb": nrgb, "depth": ndepth}
        or lock["keyframe_count"] != keys
    ):
        raise ValueError("V3 A source lock differs from metadata audit")


def checked_lock(path, expected_sha):
    """Validate a previously published camera-only source lock, not reference data."""
    payload = Path(path).read_bytes()
    if hashlib.sha256(payload).hexdigest() != expected_sha:
        raise ValueError("Unexpected source lock digest")
    lock = json.loads(payload)
    required = {
        "sequence",
        "archive_sha256",
        "archive_bytes",
        "index_sha256",
        "index_counts",
        "keyframe_count",
    }
    if (
        set(lock) not in (required, required | {"timing_protocol"})
        or ("timing_protocol" in lock and lock["timing_protocol"] != rgbd_chain.V3_A)
        or lock["sequence"] not in FR3_SEQUENCES
        or set(lock["index_sha256"]) != {"rgb", "depth"}
        or set(lock["index_counts"]) != {"rgb", "depth"}
        or any(
            type(x) is not str or not re.fullmatch(r"[a-f0-9]{64}", x)
            for x in (lock["archive_sha256"], *lock["index_sha256"].values())
        )
        or any(
            type(x) is not int or x <= 0
            for x in (lock["archive_bytes"], lock["keyframe_count"], *lock["index_counts"].values())
        )
    ):
        raise ValueError("Invalid fr3 camera-only source lock")
    if "timing_protocol" in lock:
        check_v3_a_lock(lock)
    return lock


def digest(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def tools_revision(*extra):
    """Record the exact checkout; refuse modified estimator/export source files."""
    root = Path(__file__).resolve().parents[2]
    files = [
        str(Path(source).resolve().relative_to(root))
        for source in (
            rgbd_chain.__file__,
            rgbd_odometry.__file__,
            stereo_vo.__file__,
            __file__,
            *extra,
        )
    ]
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
    if not re.fullmatch(r"[a-f0-9]{40}|[a-f0-9]{64}", sha):
        raise ValueError("Invalid tools Git revision")
    subprocess.run(["git", "diff", "HEAD", "--quiet", "--", *files], cwd=root, check=True)
    # A diff cannot detect an untracked file. Require all of them to exist in HEAD.
    for file in files:
        subprocess.run(["git", "cat-file", "-e", f"HEAD:{file}"], cwd=root, check=True)
    return sha


def index_rows(payload, kind):
    """Parse exact integer ns and strictly indexed camera filenames."""
    if kind not in ("rgb", "depth"):
        raise ValueError("Only camera indexes are permitted")
    rows = {}
    for line in payload.decode("ascii").splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        cols = line.split()
        if len(cols) != 2 or not re.fullmatch(r"[0-9]+\.[0-9]{1,9}", cols[0]):
            raise ValueError("Malformed camera index row")
        seconds, fraction = cols[0].split(".")
        stamp = int(seconds) * 1_000_000_000 + int(fraction.ljust(9, "0"))
        name = f"{kind}/{cols[0]}.png"
        if cols[1] != name or stamp in rows:
            raise ValueError("Mismatched or duplicate camera index row")
        rows[stamp] = name
    rgbd_chain.timestamps(rows)
    return rows


def extract_camera_members(archive, root, index_hashes, prefix=PREFIX):
    """Stream only allowlisted member names to a fresh temporary directory.

    Avoid tar.extract, tar member paths, links, reference payloads and unbounded
    member allocation. The caller verifies the exact source archive before use.
    """
    root = Path(root)
    for kind in index_hashes:
        (root / kind).mkdir()
    indexes, frames, seen = {}, {}, set()
    with tarfile.open(archive, "r|gz") as stream:
        for member in stream:
            if member.name in seen:
                raise ValueError("Duplicate archive member")
            seen.add(member.name)
            if not member.name.startswith(prefix):
                continue
            name = member.name[len(prefix) :]
            index = name in ("rgb.txt", "depth.txt")
            frame = re.fullmatch(r"(rgb|depth)/[0-9]+\.[0-9]{1,9}\.png", name)
            if not index and not frame:
                continue  # never extract groundtruth.txt, accelerometer or other members
            if not member.isfile() or not 0 < member.size <= MAX_MEMBER_BYTES:
                raise ValueError("Invalid camera member")
            with stream.extractfile(member) as source:
                payload = source.read(MAX_MEMBER_BYTES + 1)
            if len(payload) != member.size:
                raise ValueError("Truncated camera member")
            sha = hashlib.sha256(payload).hexdigest()
            if index:
                kind = name.removesuffix(".txt")
                if sha != index_hashes[kind]:
                    raise ValueError("Camera index digest mismatch")
                indexes[kind] = index_rows(payload, kind)
            else:
                if not payload.startswith(b"\x89PNG\r\n\x1a\n"):
                    raise ValueError("Expected original PNG")
                (root / name).write_bytes(payload)
                frames[name] = sha
    if set(indexes) != set(index_hashes):
        raise ValueError("Missing camera indexes")
    if set(frames) != {name for index in indexes.values() for name in index.values()}:
        raise ValueError("Camera archive/index member sets differ")
    return indexes, frames


def native_report(rgb, depth, estimate, *, gap_ns=rgbd_chain.GAP_NS):
    """Retain relative-factor and timestamp provenance independently of anchored pose."""
    factors = {}

    def record(a, b):
        transform, metrics = estimate(a, b)
        factors[b["rgb_ns"]] = dict(
            source_to_destination=None if transform is None else transform.tolist(),
            estimator=metrics,
        )
        return transform

    rows = rgbd_chain.compose_chain(rgbd_chain.pairs(rgb, depth), record, gap_ns=gap_ns)
    previous = None
    for row in rows:
        t = row["rgb_ns"]
        paired = row["status"] == "paired"
        row.update(
            previous_paired_rgb_ns=previous if paired else None,
            dt_ns=t - previous if paired and previous is not None else None,
            source_to_destination=None,
            estimator=None,
        )
        if t in factors:
            row.update(factors[t])
        if paired:
            previous = t
    return rows


def frame_fields(row, indexes, hashes):
    fields = {}
    for kind in ("rgb", "depth"):
        t = row[f"{kind}_ns"]
        name = None if t is None else indexes[kind][t]
        fields[f"{kind}_file"] = name
        fields[f"{kind}_sha256"] = None if name is None else hashes[name]
    return fields


def export_fr1(archive, output):
    return export_locked(
        archive,
        output,
        {
            "sequence": "freiburg1_room",
            "archive_sha256": ARCHIVE_SHA256,
            "archive_bytes": ARCHIVE_BYTES,
            "index_sha256": INDEX_HASHES,
            "index_counts": {"rgb": 1362, "depth": 1360},
            "keyframe_count": 46,
        },
    )


def export_locked(archive, output, lock, lock_sha=None):
    import cv2
    import numpy as np

    archive, output = Path(archive), Path(output)
    if output.exists():
        raise FileExistsError("Export output must not already exist")
    if archive.stat().st_size != lock["archive_bytes"] or digest(archive) != lock["archive_sha256"]:
        raise ValueError("Archive differs from pinned camera source")
    sequence = lock["sequence"]
    if sequence != "freiburg1_room" and (sequence not in FR3_SEQUENCES or lock_sha is None):
        raise ValueError("Explicit pinned fr3 source lock required")
    if "timing_protocol" in lock:
        check_v3_a_lock(lock)
    calibration, calibration_sha = rgbd_chain.calibration(sequence)
    revision = tools_revision()
    # Keep original full-rate images temporary. Only selected keyframes and relative
    # provenance are published, not raw native images or reference.
    with tempfile.TemporaryDirectory(prefix="rgbd-tum-") as temp:
        root = Path(temp)
        indexes, hashes = extract_camera_members(
            archive, root, lock["index_sha256"], prefix=f"rgbd_dataset_{sequence}/"
        )
        if {kind: len(index) for kind, index in indexes.items()} != lock["index_counts"]:
            raise ValueError("Unexpected frozen index lengths")

        timing = None
        rgb_times = tuple(indexes["rgb"])
        if "timing_protocol" in lock:
            if lock["timing_protocol"] != rgbd_chain.V3_A or lock_sha is None:
                raise ValueError("Unknown or unlocked timing protocol")
            timing = rgbd_chain.v3_a_timing(sequence, rgb_times, indexes["depth"])
            rgb_times = rgb_times[timing["prefix_rgb_rows"] :]
        gap_ns = rgbd_chain.GAP_NS if timing is None else timing["max_native_gap_ns"]

        @lru_cache(maxsize=2)
        def load(rgb_ns, depth_ns):
            rgb = cv2.imread(str(root / indexes["rgb"][rgb_ns]), cv2.IMREAD_GRAYSCALE)
            depth = cv2.imread(str(root / indexes["depth"][depth_ns]), cv2.IMREAD_UNCHANGED)
            if rgb is None or depth is None:
                raise ValueError("Cannot decode source camera PNG")
            return rgb, depth

        def estimate(a, b):
            a_rgb, a_depth = load(a["rgb_ns"], a["depth_ns"])
            b_rgb, b_depth = load(b["rgb_ns"], b["depth_ns"])
            return rgbd_odometry.adjacent_factor(a_rgb, b_rgb, a_depth, b_depth, calibration)

        rows = native_report(rgb_times, indexes["depth"], estimate, gap_ns=gap_ns)
        key_rows = rgbd_chain.keyframe_chain(
            rows, rgbd_chain.pairs(rgb_times, indexes["depth"], keyframes=True)
        )
        if len(key_rows) != lock["keyframe_count"]:
            raise ValueError("Unexpected frozen keyframe count")
        for row in rows + key_rows:
            row.update(frame_fields(row, indexes, hashes))

        # Assemble an entire new result directory before publishing; never overwrite
        # an existing export. Same-filesystem staging makes the final rename atomic.
        output.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix=".rgbd-export-", dir=output.parent) as stage:
            publish = Path(stage) / "result"
            publish.mkdir()
            for kind in ("rgb", "depth"):
                (publish / kind).mkdir()
            for row in key_rows:
                for kind in ("rgb", "depth"):
                    name = row[f"{kind}_file"]
                    if name is not None:
                        shutil.copyfile(root / name, publish / name)
            native_file = publish / "native.json"
            native_file.write_text(json.dumps(rows, indent=2, allow_nan=False) + "\n")
            manifest = dict(
                schema_version=1,
                sequence=sequence,
                archive_sha256=lock["archive_sha256"],
                index_sha256=lock["index_sha256"],
                calibration=calibration,
                calibration_sha256=calibration_sha,
                tools_commit=revision,
                implementation_sha256={
                    Path(module.__file__).name: digest(module.__file__)
                    for module in (rgbd_chain, rgbd_odometry, stereo_vo)
                }
                | {Path(__file__).name: digest(__file__)},
                opencv_version=cv2.__version__,
                numpy_version=np.__version__,
                coordinate_system="OpenCV optical x-right, y-down, z-forward; metres",
                native_report="native.json",
                native_report_sha256=digest(native_file),
                native_files="archive-relative original PNG names; only selected keyframes copied",
                keyframe_files="paths relative to this manifest; original unmodified PNG bytes",
                keyframes=key_rows,
            )
            if lock_sha is not None:
                manifest["source_lock_sha256"] = lock_sha
            if timing is not None:
                manifest["timing_policy"] = timing
            (publish / "manifest.json").write_text(
                json.dumps(manifest, indent=2, allow_nan=False) + "\n"
            )
            if output.exists():
                raise FileExistsError("Export output appeared during processing")
            publish.rename(output)
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--lock", type=Path)
    parser.add_argument("--lock-sha256")
    args = parser.parse_args()
    if (args.lock is None) != (args.lock_sha256 is None):
        parser.error("--lock and --lock-sha256 must be supplied together")
    if args.lock is None:
        result = export_fr1(args.archive, args.output)
    else:
        lock = checked_lock(args.lock, args.lock_sha256)
        result = export_locked(args.archive, args.output, lock, args.lock_sha256)
    print(
        json.dumps(
            {
                "keyframes": len(result["keyframes"]),
                "anchored": sum(row["camera_to_anchor"] is not None for row in result["keyframes"]),
                "manifest_sha256": digest(args.output / "manifest.json"),
            }
        )
    )


if __name__ == "__main__":
    main()
