import hashlib
import json
import struct
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from . import backup_trial_fixture
from .backup_trial_fixture import (
    MAX_FLOOR_BYTES,
    NEAR_LIMIT_SURVEYS,
    POINT,
    POINT_LIMIT,
    make_fixture,
    manifest,
)


class BackupTrialFixtureTest(unittest.TestCase):
    def test_synthetic_valid_geometry_contract_and_reproducibility(self):
        with tempfile.TemporaryDirectory() as tmp:
            a = Path(tmp) / "a.zip"
            b = Path(tmp) / "b.zip"
            info = make_fixture(a, surveys=2, points=5)
            self.assertEqual(info, make_fixture(b, surveys=2, points=5))
            self.assertEqual(a.read_bytes(), b.read_bytes())
            with zipfile.ZipFile(a) as archive:
                self.assertEqual(archive.testzip(), None)
                self.assertEqual(
                    archive.namelist(), ["floor.json", "geometry-0.xyz", "geometry-1.xyz"]
                )
                metadata = json.loads(archive.read("floor.json"))
                self.assertEqual(metadata["version"], 1)
                self.assertEqual(len(metadata["floor"]["surveys"]), 2)
                self.assertTrue(all(s["geometry"] for s in metadata["floor"]["surveys"]))
                digest = hashlib.sha256()
                entry_digests = []
                for name in archive.namelist()[1:]:
                    raw = archive.read(name)
                    digest.update(raw)
                    entry_digests.append(hashlib.sha256(raw).digest())
                    self.assertEqual(len(raw), 5 * POINT.size)
                    for x, y, z in struct.iter_unpack(">fff", raw):
                        self.assertTrue(0 <= x <= 10 and 0 <= y <= 8 and 0 <= z <= 3)
                self.assertEqual(digest.hexdigest(), info["geometry_sha256"])
                self.assertEqual(
                    hashlib.sha256(b"".join(sorted(entry_digests))).hexdigest(),
                    info["geometry_multiset_sha256"],
                )
                self.assertEqual(
                    sum(f.file_size for f in archive.infolist()), info["uncompressed_bytes"]
                )

    def test_default_is_near_but_below_floor_limit(self):
        size = len(manifest(NEAR_LIMIT_SURVEYS)) + NEAR_LIMIT_SURVEYS * POINT_LIMIT * POINT.size
        self.assertLessEqual(size, MAX_FLOOR_BYTES)
        self.assertGreater(size, MAX_FLOOR_BYTES * 0.99)

    def test_refuses_overwrite_invalid_sizes_and_low_disk(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "existing.zip"
            path.write_bytes(b"keep")
            with self.assertRaises(FileExistsError):
                make_fixture(path, 1, 1)
            self.assertEqual(path.read_bytes(), b"keep")
            out = Path(tmp) / "new.zip"
            with self.assertRaises(ValueError):
                make_fixture(out, NEAR_LIMIT_SURVEYS + 1, 1)
            with self.assertRaises(ValueError):
                make_fixture(out, 1, POINT_LIMIT + 1)
            with patch.object(backup_trial_fixture.shutil, "disk_usage") as disk:
                disk.return_value.free = 1
                with self.assertRaisesRegex(ValueError, "Not enough storage"):
                    make_fixture(out, 1, 1)
            self.assertFalse(out.exists())
