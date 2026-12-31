import unittest

from tools.evaluation.revisit_verdict import (
    paired_relative_checks,
    reference_pieces,
    score_revisits,
    verdict,
)


class RevisitVerdictTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import numpy as np
        except ImportError:
            raise unittest.SkipTest("NumPy unavailable") from None
        cls.np = np

    def pose(self, x):
        p = self.np.eye(4)
        p[0, 3] = x
        return p

    def test_signed_categories(self):
        for x, y, label in (
            (0.05, 2, "correct"),
            (0.051, 2, "imprecise"),
            (0.2, 10, "imprecise"),
            (0.201, 0, "false"),
            (0, 10.01, "false"),
            (None, None, "unscored"),
            (float("nan"), 0, "unscored"),
            (0, float("nan"), "unscored"),
            (float("inf"), 0, "unscored"),
            (-0.1, 0, "unscored"),
        ):
            self.assertEqual(verdict(x, y), label)

    def test_accepted_applied_and_nonopportunity_correct(self):
        times = [1_000_000_000, 21_000_000_000, 41_000_000_000]
        keys = [dict(rgb_ns=t, target_ns=t) for t in times]
        refs = {t: self.pose(x) for t, x in zip(times, (0, 1.5, 0))}
        proposals = [
            dict(earlier=0, later=1, reason=None, group=0, later_in_earlier=self.pose(1.5)),
            dict(earlier=0, later=2, reason=None, group=0, later_in_earlier=self.pose(0.1)),
            dict(earlier=1, later=2, reason="no_chain_pose"),
        ]
        selected = [dict(earlier=0, later=1, group=0, applied=True)]
        r = score_revisits(keys, proposals, refs.get, selected)
        self.assertEqual(r["accepted"]["correct"], 1)
        self.assertEqual(r["accepted"]["imprecise"], 1)
        self.assertEqual(r["applied"]["correct"], 1)
        self.assertFalse(r["rows"][0]["true_return"])
        self.assertTrue(r["rows"][1]["true_return"])
        self.assertEqual(r["opportunity_count"], 1)
        self.assertIsNone(score_revisits(keys, proposals, refs.get)["applied"])
        with self.assertRaises(ValueError):
            score_revisits(keys, proposals[:-1], refs.get)
        with self.assertRaises(ValueError):
            score_revisits(
                keys,
                proposals,
                refs.get,
                selected + [dict(earlier=0, later=2, group=0, applied=True)],
            )

    def test_fixed_arc_pieces_and_no_coverage_change(self):
        times = [1_000_000_000 + i * 1_000_000_000 for i in range(7)]
        keys = [dict(rgb_ns=t) for t in times]
        refs = {t: self.pose(x) for t, x in zip(times, range(7))}
        pieces = reference_pieces(times, keys, refs.get)
        self.assertEqual([(p["first"], p["last"]) for p in pieces], [(0, 2), (2, 4), (4, 6)])
        before = [self.pose(x * 1.1) if x != 2 else None for x in range(7)]
        after = [self.pose(x) if x != 2 else None for x in range(7)]
        result = paired_relative_checks(keys, before, after, refs.get, pieces)
        self.assertEqual(result["total"], 3)
        self.assertEqual(result["scored"], 1)
        self.assertAlmostEqual(result["rows"][-1]["translation_harm_m"], -0.2)
        self.assertAlmostEqual(result["translation_m"]["rms_harm"], -0.2)
        self.assertAlmostEqual(result["translation_m"]["max_piece_harm"], -0.2)
        with self.assertRaises(ValueError):
            paired_relative_checks(keys, before, [self.pose(x) for x in range(7)], refs.get, pieces)
        # Missing reference creates a new segment; cannot build cut across it.
        del refs[times[3]]
        self.assertEqual(
            [(p["first"], p["last"]) for p in reference_pieces(times, keys, refs.get)],
            [(0, 2), (4, 6)],
        )

    def test_same_mark_is_explicit(self):
        times = [1, 2]
        keys = [dict(rgb_ns=t) for t in times]
        refs = {1: self.pose(0), 2: self.pose(0)}
        before = [self.pose(0), self.pose(0.4)]
        after = [self.pose(0), self.pose(0.05)]
        res = paired_relative_checks(
            keys, before, after, refs.get, [dict(first=0, last=1, same_mark=True)]
        )
        self.assertAlmostEqual(res["rows"][0]["same_mark_error_before_m"], 0.4)
        self.assertAlmostEqual(res["rows"][0]["same_mark_error_after_m"], 0.05)

    def test_nonfinite_reference_is_missing_and_not_correct(self):
        times = [1_000_000_000, 21_000_000_000]
        keys = [dict(rgb_ns=t, target_ns=t) for t in times]
        refs = {times[0]: self.pose(0), times[1]: self.pose(float("nan"))}
        proposals = [dict(earlier=0, later=1, reason=None, group=0, later_in_earlier=self.pose(0))]
        r = score_revisits(keys, proposals, refs.get)
        self.assertEqual(r["accepted"]["unscored"], 1)
        self.assertEqual(r["accepted"]["correct"], 0)
        self.assertEqual(r["reference_unavailable"], 1)
        self.assertEqual(reference_pieces(times, keys, refs.get), [])
        result = paired_relative_checks(
            keys, [self.pose(0)] * 2, [self.pose(0)] * 2, refs.get, [dict(first=0, last=1)]
        )
        self.assertEqual(result["scored"], 0)

    def test_same_mark_rejects_distant_reference(self):
        keys = [dict(rgb_ns=t) for t in (1, 2)]
        refs = {1: self.pose(0), 2: self.pose(0.06)}
        poses = [self.pose(0), self.pose(0.06)]
        with self.assertRaisesRegex(ValueError, "exceed 5 cm"):
            paired_relative_checks(
                keys, poses, poses, refs.get, [dict(first=0, last=1, same_mark=True)]
            )
