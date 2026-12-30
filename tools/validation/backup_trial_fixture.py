"""Generate a deterministic, entirely synthetic legacy floor ZIP for backup trials."""

import argparse
import hashlib
import json
import random
import shutil
import struct
import zipfile
from pathlib import Path

# Match the current floor archive limits in BackupFormat.kt, not the capture format.
MAX_FLOOR_BYTES = 64 * 1024 * 1024
POINT_LIMIT = 180_000
NEAR_LIMIT_SURVEYS = 31
POINT = struct.Struct(">fff")  # Stored survey geometry uses big-endian XYZ float32.
BATCH = 4096


def manifest(surveys):
    return json.dumps(
        {
            "version": 1,
            "floor": {
                "property": "Synthetic backup trial",
                "name": f"{surveys} synthetic scans",
                "width": 10.0,
                "height": 8.0,
                "surveys": [
                    {
                        "id": f"synthetic-survey-{i:03d}",
                        "started": 1000 + i,
                        "geometry": True,
                        "samples": [{"p": {"x": 1.0, "y": 2.0}, "time": 1000 + i, "rssi": -60}],
                    }
                    for i in range(surveys)
                ],
            },
        },
        separators=(",", ":"),
    ).encode("utf-8")


def entry(name):
    result = zipfile.ZipInfo(name, date_time=(2000, 1, 1, 0, 0, 0))
    result.compress_type = zipfile.ZIP_DEFLATED
    return result


def point_chunks(points, rng):
    # Plausible finite metre coordinates, varied to avoid an all-zero compressible test.
    for start in range(0, points, BATCH):
        n = min(points - start, BATCH)
        raw = bytearray(n * POINT.size)
        for i in range(n):
            POINT.pack_into(
                raw, i * POINT.size, rng.random() * 10, rng.random() * 8, rng.random() * 3
            )
        yield raw


def make_fixture(output, surveys=NEAR_LIMIT_SURVEYS, points=POINT_LIMIT, seed=39):
    """No personal input; model and sizes mimic a valid full floor near the existing backup limit."""
    if type(surveys) is not int or not 1 <= surveys <= NEAR_LIMIT_SURVEYS:
        raise ValueError(f"surveys must be 1..{NEAR_LIMIT_SURVEYS}")
    if type(points) is not int or not 1 <= points <= POINT_LIMIT:
        raise ValueError(f"points must be 1..{POINT_LIMIT}")
    output = Path(output)
    if output.exists():
        raise FileExistsError(output)
    metadata = manifest(surveys)
    total = len(metadata) + surveys * points * POINT.size
    if total > MAX_FLOOR_BYTES:
        raise ValueError("Synthetic floor would exceed the current floor backup limit")
    if shutil.disk_usage(output.parent).free < total + (1 << 20):
        raise ValueError("Not enough storage for synthetic fixture")
    rng = random.Random(seed)
    digest = hashlib.sha256()
    entry_digests = []
    created = False
    try:
        # The input is intentionally legacy plaintext so the test can exercise importing it,
        # encrypted export, and encrypted restore through the actual app UI.
        with output.open("xb") as stream:
            created = True
            with zipfile.ZipFile(stream, "w") as archive:
                archive.writestr(entry("floor.json"), metadata)
                for i in range(surveys):
                    cloud_digest = hashlib.sha256()
                    with archive.open(entry(f"geometry-{i}.xyz"), "w") as geometry:
                        for chunk in point_chunks(points, rng):
                            geometry.write(chunk)
                            digest.update(chunk)
                            cloud_digest.update(chunk)
                    entry_digests.append(cloud_digest.digest())
    except BaseException:
        if created:
            output.unlink(missing_ok=True)
        raise
    return {
        "synthetic": True,
        "surveys": surveys,
        "points_per_survey": points,
        "uncompressed_bytes": total,
        "zip_bytes": output.stat().st_size,
        "geometry_sha256": digest.hexdigest(),
        "geometry_multiset_sha256": hashlib.sha256(b"".join(sorted(entry_digests))).hexdigest(),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="new synthetic legacy ZIP; never overwritten")
    parser.add_argument("--surveys", type=int, default=NEAR_LIMIT_SURVEYS)
    parser.add_argument("--points-per-survey", type=int, default=POINT_LIMIT)
    args = parser.parse_args()
    print(json.dumps(make_fixture(args.output, args.surveys, args.points_per_survey), indent=2))


if __name__ == "__main__":
    main()
