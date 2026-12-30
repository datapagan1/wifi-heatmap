"""Immutable local capture source fingerprint helpers."""

import hashlib

from tools.capture.reader import AUXILIARY_STREAMS, GEOMETRY_STREAMS

SOURCE_NAMES = sorted(
    {
        "manifest.json",
        "complete.json",
        "poses.csv",
        "wifi.csv",
        "depth.csv",
        "depth.bin",
        "video_clips.csv",
        "video_config.bin",
        "video.csv",
        "video.bin",
    }
    | {k + ".jsonl" for k in AUXILIARY_STREAMS}
    | {k + ext for k in GEOMETRY_STREAMS for ext in (".csv", ".bin")}
)


def digest(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError("Artifact/source is not a regular local file")
    before = path.stat()
    with path.open("rb") as stream:
        value = hashlib.file_digest(stream, "sha256").hexdigest()
    after = path.stat()
    if (before.st_size, before.st_mtime_ns, before.st_ino) != (
        after.st_size,
        after.st_mtime_ns,
        after.st_ino,
    ):
        raise ValueError("File changed during hashing")
    return dict(bytes=before.st_size, sha256=value)


def signature(root):
    result = {}
    for name in SOURCE_NAMES:
        path = root / name
        if path.is_symlink():
            raise ValueError("Capture source symbolic link is not allowed")
        if path.exists():
            if not path.is_file():
                raise ValueError("Invalid capture source file")
            stat = path.stat()
            result[name] = (stat.st_size, stat.st_mtime_ns, stat.st_ino)
    return result
