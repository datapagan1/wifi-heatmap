"""Fabricated score summaries; no real held-out reference or prediction."""

import copy
import unittest

from tools.evaluation import revisit_paths as paths


def report(name):
    first, key_count, pair_count, timing_digest, ref_sha = paths.SOURCES[name]
    rows = [
        dict(timestamp_ns=first + i * 10**9, pose_present=True, reference_present=True)
        for i in range(key_count)
    ]
    pairs = [
        dict(earlier=i, later=j, accepted=False, applied=False, verdict=None, true_return=False)
        for j in range(key_count)
        for i in range(j)
        if j - i >= 19
    ][:pair_count]
    pairs[0].update(accepted=True, applied=True, verdict="correct", true_return=True)
    counts = dict(correct=1, imprecise=0, false=0, unscored=0)
    return dict(
        timing_policy=dict(
            protocol="v3-a-tum-metadata",
            first_rgb_ns=first,
            index_timestamps_sha256=timing_digest,
            max_native_gap_ns=110_000_000,
        ),
        reference_sha256=ref_sha,
        original_v2_source_eligibility="ineligible_fixed_first_anchor",
        before=dict(total=key_count, scored=key_count, rows=copy.deepcopy(rows)),
        after=dict(total=key_count, scored=key_count, rows=copy.deepcopy(rows)),
        revisit_verdict=dict(
            eligible=pair_count,
            reference_unavailable=0,
            accepted=counts.copy(),
            applied=counts.copy(),
            rows=pairs,
        ),
        absolute_harm=dict(
            position_m=dict(rms=-0.05, p95=0.01, maximum=0.03), endpoint=dict(translation_m=-0.10)
        ),
        fixed_reference_arc_pieces=dict(
            total=3,
            scored=3,
            translation_m=dict(rms_harm=-0.01, max_piece_harm=0.02),
            rotation_deg=dict(rms_harm=0.1, max_piece_harm=0.4),
        ),
    )


class RevisitPathsTest(unittest.TestCase):
    def setUp(self):
        self.reports = {name: report(name) for name in paths.SOURCES}

    def test_both_primaries_and_strict_safety_separate(self):
        result = paths.evaluate(self.reports)
        self.assertTrue(result["research_pass"])
        self.assertFalse(result["original_v2_pass"])
        self.assertFalse(result["automatic_application_authorized"])
        self.assertFalse(result["sequences"]["office"]["v2_strict_piece_no_harm"])
        self.reports["textured"]["absolute_harm"]["endpoint"]["translation_m"] = 0.001
        self.assertFalse(paths.evaluate(self.reports)["research_pass"])

    def test_incomplete_or_wrong_sources_refused(self):
        with self.assertRaises(ValueError):
            paths.evaluate({"office": self.reports["office"]})
        wrong = copy.deepcopy(self.reports)
        wrong["office"] = wrong["textured"]
        with self.assertRaises(ValueError):
            paths.evaluate(wrong)
        m = self.reports["office"]["revisit_verdict"]
        m["rows"][-1] = m["rows"][0]
        with self.assertRaises(ValueError):
            paths.evaluate(self.reports)

    def test_required_metrics_and_stress(self):
        self.reports["office"]["fixed_reference_arc_pieces"]["scored"] = 2
        self.assertFalse(paths.evaluate(self.reports)["research_pass"])
        self.reports["office"] = report("office")
        s = self.reports["untextured"]
        s["absolute_harm"] = dict(position_m=None, endpoint=None)
        s["fixed_reference_arc_pieces"]["scored"] = 0
        self.assertTrue(paths.evaluate(self.reports)["research_pass"])
        v = s["revisit_verdict"]
        v["rows"][0]["verdict"] = "false"
        v["accepted"].update(correct=0, false=1)
        v["applied"].update(correct=0, false=1)
        self.assertFalse(paths.evaluate(self.reports)["research_pass"])
