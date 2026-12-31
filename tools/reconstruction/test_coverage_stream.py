import copy
import hashlib
import io
import json
import shutil
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from tools.reconstruction.coverage import Coverage, observe_recording
from tools.reconstruction.coverage_stream import read_package, summarize_rows, write_package
from tools.reconstruction.test_coverage import FIXTURE

SETTINGS = dict(segment=0, origin=(-2, -2, -4), shape=(16, 8, 16), cell_m=0.25, band_m=0.5)


def descriptor(data, count):
    return dict(bytes=len(data), count=count, sha256=hashlib.sha256(data).hexdigest())


class CoverageTransportTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.source = self.root / "source"
        shutil.copytree(FIXTURE, self.source)
        self.package = self.root / "stream"

    def test_exact_golden_counts_and_deterministic_stream(self):
        before = {p.name: p.read_bytes() for p in self.source.iterdir()}
        legacy = observe_recording(self.source, self.root / "legacy.json", **SETTINGS)
        metadata = write_package(self.source, self.package, **SETTINGS)
        self.assertEqual(
            metadata["rows"]["sha256"],
            "1903114e47cf68e115da6e96c9992caecf5021e5b993f36b6b64b5d0605a03ad",
        )
        self.assertEqual(metadata["source"], legacy["source"])
        self.assertEqual(
            metadata["selected_ids_sha256_le_u64"], legacy["selected_ids_sha256_le_u64"]
        )
        for band in range(8):
            result = read_package(self.source, self.package, band)
            self.assertEqual(result["band_cells"], legacy["bands"][band]["cells"])
            self.assertEqual(
                result["total_cells"], dict(surface=1, free=3, conflicting=0, unknown=2044)
            )
        repeat = self.root / "repeat"
        write_package(self.source, repeat, **SETTINGS)
        self.assertEqual(
            {p.name: p.read_bytes() for p in self.package.iterdir()},
            {p.name: p.read_bytes() for p in repeat.iterdir()},
        )
        self.assertEqual(before, {p.name: p.read_bytes() for p in self.source.iterdir()})
        with self.assertRaises(ValueError):
            write_package(self.source, self.package, **SETTINGS)
        with self.assertRaises(ValueError):
            write_package(self.source, self.source / "forbidden", **SETTINGS)

    def test_android_golden_stream_is_regenerated_from_actual_capture(self):
        resources = Path(__file__).parents[2] / "app/src/test/resources"
        with zipfile.ZipFile(resources / "reconstruction-candidate-v1.zip") as archive:
            archive.extractall(self.root / "android_fixture")
        source = self.root / "android_fixture/capture"
        write_package(source, self.package, **{**SETTINGS, "origin": (-2.0, -2.0, -4.0)})
        for name in ("coverage.json", "cells.csv"):
            self.assertEqual(
                (self.package / name).read_bytes(), (resources / "coverage-v2" / name).read_bytes()
            )
        band = read_package(source, self.package, 4)
        self.assertEqual(
            band["total_cells"], dict(surface=8, free=212, conflicting=72, unknown=1756)
        )
        self.assertEqual(band["band_cells"], dict(surface=0, free=36, conflicting=16, unknown=204))

    def test_empty_conflicts_and_band_order(self):
        data = b"0,1,1\n3,0,2\n4,1,0\n"
        total, band = summarize_rows(io.BytesIO(data), descriptor(data, 3), (2, 2, 2), 2, 0)
        self.assertEqual(total, dict(surface=1, free=1, conflicting=1, unknown=5))
        self.assertEqual(band, dict(surface=1, free=0, conflicting=1, unknown=2))
        total, band = summarize_rows(io.BytesIO(b""), descriptor(b"", 0), (2, 2, 2), 2, 0)
        self.assertEqual(total["unknown"], 8)
        self.assertEqual(band["unknown"], 4)

    def test_malformed_rows_and_digest(self):
        for data in (
            b"00,1,0\n",
            b"-1,1,0\n",
            b"0,1,0\r\n",
            b"0,1,0",
            b"0,0,0\n",
            b"8,1,0\n",
            b"0,3,0\n",
            b"1,1,0\n0,1,0\n",
            b"0,1,0\n0,1,0\n",
            b"0,99999999999999999999999999,0\n",
            b"0,1,0\n\n",
        ):
            with self.subTest(data=data), self.assertRaises(ValueError):
                summarize_rows(
                    io.BytesIO(data), descriptor(data, data.count(b"\n")), (2, 2, 2), 2, 0
                )
        data = b"0,1,0\n"
        for bad in (dict(sha256="0" * 64), dict(count=2), dict(bytes=4), dict(bytes=9)):
            with self.assertRaises(ValueError):
                summarize_rows(io.BytesIO(data), {**descriptor(data, 1), **bad}, (2, 2, 2), 2, 0)

    def test_provenance_and_exact_package_validation(self):
        metadata = write_package(self.source, self.package, **SETTINGS)
        header = self.package / "coverage.json"
        original = header.read_bytes()
        for bad in (
            dict(source_kind="SMOOTHED"),
            dict(pictures=True),
            dict(shape_xyz=[0, 1, 1]),
            dict(schema_version=2.0),
            dict(selected_ids_sha256_le_u64="0" * 64),
            dict(valid_pixels=8),
            dict(depth_replay={}),
            dict(extra=1),
        ):
            header.write_text(json.dumps({**metadata, **bad}))
            with self.assertRaises(ValueError):
                read_package(self.source, self.package, 4)
        header.write_bytes(original)
        (self.package / "extra").write_text("extra")
        with self.assertRaises(ValueError):
            read_package(self.source, self.package, 4)
        (self.package / "extra").unlink()
        (self.source / "manifest.json").write_bytes(
            (self.source / "manifest.json").read_bytes() + b"\n"
        )
        with self.assertRaisesRegex(ValueError, "Source fingerprint mismatch"):
            read_package(self.source, self.package, 4)

    def test_sparse_tall_grid_does_not_build_legacy_bands(self):
        # Sparse height bands must not allocate the old per-band JSON list.
        tall = {**SETTINGS, "shape": (1, 100000, 1)}
        with patch.object(Coverage, "report", side_effect=AssertionError("legacy report called")):
            write_package(self.source, self.package, **tall)
        result = read_package(self.source, self.package, 99999)
        self.assertEqual(sum(result["total_cells"].values()), 100000)
        self.assertEqual(result["band_cells"]["unknown"], 1)

    def test_header_duplicates_and_actual_payload_mutation(self):
        write_package(self.source, self.package, **SETTINGS)
        header = self.package / "coverage.json"
        original = header.read_bytes()
        header.write_bytes(b'{"schema_version":2,' + original[1:])
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            read_package(self.source, self.package, 4)
        header.write_bytes(original)
        (self.package / "cells.csv").write_bytes(b"0,1,0\n")
        with self.assertRaisesRegex(ValueError, "digest"):
            read_package(self.source, self.package, 4)

    def test_nested_identity_and_replay_counts_are_exact_json_types(self):
        metadata = write_package(self.source, self.package, **SETTINGS)
        header = self.package / "coverage.json"
        for path, replacement in (
            (("source", "segment_observations", "raw_depth"), True),
            (("source", "capture_complete"), 1),
            (("source", "schema_version"), 1.0),
            (("depth_replay", "by_kind", "RAW", "selected"), True),
            (("depth_replay", "capture_complete"), 1),
        ):
            modified = copy.deepcopy(metadata)
            field = modified
            for key in path[:-1]:
                field = field[key]
            field[path[-1]] = replacement
            header.write_text(json.dumps(modified))
            with self.subTest(path=path), self.assertRaises(ValueError):
                read_package(self.source, self.package, 4)

    def test_recovered_source_explicit(self):
        (self.source / "complete.json").unlink()
        write_package(self.source, self.package, **SETTINGS)
        self.assertFalse(read_package(self.source, self.package, 4)["capture_complete"])
