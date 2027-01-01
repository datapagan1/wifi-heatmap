"""Contracts for the fresh partial-map geometry diagnostic."""

import unittest

from tools.evaluation.segment_context_stress import SEEDS, map_sides, query_view, source_views


class SegmentContextStressTest(unittest.TestCase):
    def test_new_roster_and_query_independent_of_map_condition(self):
        for seed in SEEDS:
            _, period, views = source_views(seed)
            self.assertEqual([phase for phase, _ in views], ["initial"] * 3 + ["context"] * 3)
            phase, (p, yaw, pitch) = views[0]
            moved_phase, (moved, turned, tilted) = query_view(views[0], period)
            self.assertEqual(moved_phase, phase)
            self.assertAlmostEqual(moved[0] - p[0], period + 0.14)
            self.assertAlmostEqual(turned - yaw, 10)
            self.assertAlmostEqual(tilted - pitch, 3)
            self.assertEqual(map_sides(False), (0, 1))
            self.assertEqual(map_sides(True), (0,))
        with self.assertRaises(ValueError):
            source_views(53001)
