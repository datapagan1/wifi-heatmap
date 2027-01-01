"""Verify local segment preservation without inventing a global bridge."""

import unittest
from importlib.util import find_spec

from tools.reconstruction.rgbd_chain import compose_chain
from tools.reconstruction.segment_chain import compose_segments


@unittest.skipUnless(find_spec("numpy"), "Need NumPy")
class SegmentChainTest(unittest.TestCase):
    def setUp(self):
        import numpy as np

        self.np = np
        self.step = np.eye(4)
        self.step[0, 3] = -0.3  # previous camera to current, inverse into origin

    def rows(self, times, missing=()):
        return [
            {"rgb_ns": time * 1_000_000, "status": "paired" if i not in missing else "missing"}
            for i, time in enumerate(times)
        ]

    def test_failed_factor_restarts_local_but_not_global_pose(self):
        rows = self.rows([1, 34, 67, 100, 133])
        calls = []

        def estimator(a, b):
            calls.append((a["rgb_ns"], b["rgb_ns"]))
            return None if b["rgb_ns"] == 67_000_000 else self.step

        original = compose_chain(rows, estimator)
        expected = calls.copy()
        calls.clear()
        actual = compose_segments(rows, estimator)
        self.assertEqual(calls, expected)
        self.assertEqual([row["segment"] for row in actual], [0, 0, 1, 1, 1])
        for old, new in zip(original, actual, strict=True):
            self.assertEqual(old, {key: new[key] for key in old})
        self.assertEqual([row["camera_to_anchor"] for row in actual[2:]], [None] * 3)
        self.np.testing.assert_allclose(
            [row["camera_to_segment"][0][3] for row in actual], [0, 0.3, 0, 0.3, 0.6]
        )
        self.assertEqual(
            [row["segment_origin_rgb_ns"] for row in actual], [1_000_000] * 2 + [67_000_000] * 3
        )

    def test_missing_initial_and_gap_do_not_compose_across_break(self):
        rows = self.rows([1, 34, 67, 100, 300, 333], missing=(0, 2))
        calls = []

        def estimator(a, b):
            calls.append((a["rgb_ns"], b["rgb_ns"]))
            return self.step

        output = compose_segments(rows, estimator)
        self.assertEqual(calls, [(34_000_000, 100_000_000), (300_000_000, 333_000_000)])
        self.assertEqual([row["camera_to_anchor"] for row in output], [None] * 6)
        self.assertEqual([row["segment"] for row in output], [None, 1, None, 1, 2, 2])
        for i in (0, 2):
            self.assertIsNone(output[i]["camera_to_segment"])
            self.assertIsNone(output[i]["segment_origin_rgb_ns"])
        self.assertEqual(output[4]["factor"], "gap")
        self.np.testing.assert_allclose(output[4]["camera_to_segment"], self.np.eye(4))

    def test_rotation_and_translation_order(self):
        rows = self.rows([1, 34, 67])
        rotated = self.np.array(
            [[0, -1, 0, 1], [1, 0, 0, 0], [0, 0, 1, 0], [0, 0, 0, 1]], dtype=float
        )
        factors = iter([rotated, self.step])
        actual = compose_segments(rows, lambda a, b: next(factors))
        self.np.testing.assert_allclose(
            actual[-1]["camera_to_segment"],
            self.np.linalg.inv(rotated) @ self.np.linalg.inv(self.step),
        )
        self.assertEqual(actual[-1]["camera_to_segment"], actual[-1]["camera_to_anchor"])

    def test_no_pairs_and_invalid_factors(self):
        rows = self.rows([1, 34], missing=(0, 1))
        actual = compose_segments(rows, lambda a, b: self.fail("unexpected estimator call"))
        self.assertTrue(all(row["camera_to_segment"] is None for row in actual))
        with self.assertRaises(ValueError):
            compose_segments(self.rows([1, 34]), lambda a, b: self.np.zeros((4, 4)))
