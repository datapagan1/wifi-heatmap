"""Fabricated timing data only; never load held-out pictures or reference."""

import hashlib
import json
import unittest
from unittest.mock import patch

from tools.reconstruction import revisit, rgbd_chain, rgbd_export


class V3ATimingTest(unittest.TestCase):
    def test_exact_trim_and_gap_policy_recomputed(self):
        try:
            import numpy as np
        except ImportError:
            self.skipTest("NumPy required")
        seq = "freiburg3_long_office_household"
        rgb = [900_000_000, 1_000_000_000, 1_105_000_000, 1_216_000_000, 1_250_000_000]
        depth = rgb.copy()
        digest = hashlib.sha256(
            json.dumps([rgb, depth], separators=(",", ":")).encode()
        ).hexdigest()
        with patch.dict(rgbd_chain.V3_A_SOURCES, {seq: (1, rgb[1], 5, 5, 1, digest)}):
            timing = rgbd_chain.v3_a_timing(seq, rgb, depth)
            self.assertEqual(timing["prefix_rgb_rows"], 1)
            self.assertEqual(
                timing["margin_gaps"],
                [dict(before_ns=rgb[1], after_ns=rgb[2], elapsed_ns=105_000_000)],
            )

            def estimate(a, b):
                return np.eye(4), {}

            def reports(gap):
                native = rgbd_export.native_report(rgb[1:], depth, estimate, gap_ns=gap)
                keys = rgbd_chain.keyframe_chain(
                    native, rgbd_chain.pairs(rgb[1:], depth, keyframes=True)
                )
                for rows in (native, keys):
                    for row in rows:
                        for kind in ("rgb", "depth"):
                            stamp = row[f"{kind}_ns"]
                            name = f"{kind}/{stamp // 10**9}.{stamp % 10**9:09d}.png"
                            row[f"{kind}_file"] = name
                            row[f"{kind}_sha256"] = "0" * 64
                return native, keys

            native, keys = reports(rgbd_chain.V3_A_GAP_NS)
            self.assertEqual(
                [r["factor"] for r in native], ["anchor", "accepted", "gap", "accepted"]
            )
            self.assertIsNone(native[-1]["camera_to_anchor"])
            manifest = dict(sequence=seq, source_lock_sha256="a" * 64, timing_policy=timing)
            revisit.check_chain(native, keys, manifest)
            with self.assertRaisesRegex(ValueError, "Native chain"):
                revisit.check_chain(native, keys)
            for changed in (
                timing | {"prefix_rgb_rows": 0},
                timing | {"max_native_gap_ns": 200_000_000},
                timing | {"margin_gaps": []},
                timing | {"rgb_ns": rgb[:-1]},
                timing | {"depth_ns": [depth[0] - 1] + depth[1:]},
            ):
                with self.assertRaises(ValueError):
                    revisit.check_chain(native, keys, manifest | {"timing_policy": changed})
            with self.assertRaises(ValueError):
                revisit.check_chain(native, keys, manifest | {"sequence": "freiburg1_room"})
            with self.assertRaises(ValueError):
                revisit.check_chain(native[:-1], keys, manifest)
            strict, _ = reports(rgbd_chain.GAP_NS)
            self.assertEqual(strict[1]["factor"], "gap")

    def test_lock_requires_audited_index_hashes_and_counts(self):
        seq = "freiburg3_long_office_household"
        size, rgb_sha, depth_sha = rgbd_export.V3_A_INDEX_LOCKS[seq]
        lock = dict(
            sequence=seq,
            timing_protocol=rgbd_chain.V3_A,
            archive_bytes=size,
            index_sha256={"rgb": rgb_sha, "depth": depth_sha},
            index_counts={"rgb": 2585, "depth": 2509},
            keyframe_count=88,
        )
        rgbd_export.check_v3_a_lock(lock)
        for changes in (
            dict(sequence="freiburg1_room"),
            dict(timing_protocol="custom"),
            dict(index_sha256={"rgb": "0" * 64, "depth": depth_sha}),
            dict(index_counts={"rgb": 2584, "depth": 2509}),
            dict(keyframe_count=87),
            dict(archive_bytes=size - 1),
        ):
            with self.assertRaises(ValueError):
                rgbd_export.check_v3_a_lock(lock | changes)
