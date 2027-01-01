"""Fabricated score summaries; no real held-out reference or prediction."""

import copy
import unittest

from tools.evaluation import revisit_paths as paths

TOOLS_COMMIT = "a" * 64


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
        settings_sha256=paths.SETTINGS_SHA,
        tools_commit=TOOLS_COMMIT,
        graph_tools_commit=TOOLS_COMMIT,
        implementation_sha256="b" * 64,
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
            rows=[
                dict(
                    first=a,
                    last=b,
                    before_translation_m=0.1,
                    after_translation_m=0.09,
                    before_rotation_deg=1.0,
                    after_rotation_deg=1.1,
                )
                for a, b in ((0, 17), (17, 25), (25, 30))
            ],
        ),
    )


class RevisitPathsTest(unittest.TestCase):
    def setUp(self):
        self.reports = {name: report(name) for name in paths.SOURCES}

    def test_both_primaries_and_strict_safety_separate(self):
        result = paths.evaluate(self.reports, TOOLS_COMMIT)
        self.assertTrue(result["research_pass"])
        self.assertFalse(result["original_v2_pass"])
        self.assertFalse(result["automatic_application_authorized"])
        self.assertFalse(result["sequences"]["office"]["v2_strict_piece_no_harm"])
        self.reports["textured"]["absolute_harm"]["endpoint"]["translation_m"] = 0.001
        self.assertFalse(paths.evaluate(self.reports, TOOLS_COMMIT)["research_pass"])

    def test_incomplete_or_wrong_sources_refused(self):
        with self.assertRaises(ValueError):
            paths.evaluate({"office": self.reports["office"]}, TOOLS_COMMIT)
        wrong = copy.deepcopy(self.reports)
        wrong["office"] = wrong["textured"]
        with self.assertRaises(ValueError):
            paths.evaluate(wrong, TOOLS_COMMIT)
        m = self.reports["office"]["revisit_verdict"]
        m["rows"][-1] = m["rows"][0]
        with self.assertRaises(ValueError):
            paths.evaluate(self.reports, TOOLS_COMMIT)

    def test_required_metrics_and_stress(self):
        self.reports["office"]["fixed_reference_arc_pieces"]["scored"] = 2
        with self.assertRaises(ValueError):
            paths.evaluate(self.reports, TOOLS_COMMIT)
        self.reports["office"] = report("office")
        s = self.reports["untextured"]
        s["absolute_harm"] = dict(position_m=None, endpoint=None)
        s["fixed_reference_arc_pieces"]["scored"] = 0
        for row in s["fixed_reference_arc_pieces"]["rows"]:
            for key in (
                "before_translation_m",
                "after_translation_m",
                "before_rotation_deg",
                "after_rotation_deg",
            ):
                row[key] = None
        self.assertTrue(paths.evaluate(self.reports, TOOLS_COMMIT)["research_pass"])
        v = s["revisit_verdict"]
        v["rows"][0]["verdict"] = "false"
        v["accepted"].update(correct=0, false=1)
        v["applied"].update(correct=0, false=1)
        self.assertFalse(paths.evaluate(self.reports, TOOLS_COMMIT)["research_pass"])

    def test_signed_settings_and_frozen_tools(self):
        for field, value in (
            ("settings_sha256", "0" * 64),
            ("tools_commit", "c" * 64),
            ("graph_tools_commit", "c" * 64),
            ("implementation_sha256", "c" * 64),
        ):
            reports = copy.deepcopy(self.reports)
            reports["textured"][field] = value
            with self.assertRaisesRegex(ValueError, "signed settings or frozen tools"):
                paths.evaluate(reports, TOOLS_COMMIT)
        with self.assertRaises(ValueError):
            paths.evaluate(self.reports, "c" * 64)

    def test_only_audited_isolated_missing_key_is_exempt(self):
        office = self.reports["office"]
        index, stamp = paths.ISOLATED_MISSING["office"]
        for stage in ("before", "after"):
            office[stage]["rows"][index].update(timestamp_ns=stamp, pose_present=False)
            office[stage]["scored"] -= 1
        pieces = office["fixed_reference_arc_pieces"]
        for row in pieces["rows"][:2]:
            for key in (
                "before_translation_m",
                "after_translation_m",
                "before_rotation_deg",
                "after_rotation_deg",
            ):
                row[key] = None
        pieces["scored"] = 1
        result = paths.evaluate(self.reports, TOOLS_COMMIT)
        self.assertTrue(result["research_pass"])
        self.assertEqual(len(result["sequences"]["office"]["exempt_missing_observation_pieces"]), 2)
        self.assertFalse(result["sequences"]["office"]["v2_strict_piece_no_harm"])
        wrong = copy.deepcopy(self.reports)
        for stage in ("before", "after"):
            wrong["office"][stage]["rows"][index]["timestamp_ns"] += 1
        self.assertFalse(paths.evaluate(wrong, TOOLS_COMMIT)["research_pass"])
        for stage in ("before", "after"):
            for row in office[stage]["rows"][index + 1 :]:
                row["pose_present"] = False
            office[stage]["scored"] = index
        for key in (
            "before_translation_m",
            "after_translation_m",
            "before_rotation_deg",
            "after_rotation_deg",
        ):
            pieces["rows"][2][key] = None
        pieces["scored"] = 0
        self.assertFalse(paths.evaluate(self.reports, TOOLS_COMMIT)["research_pass"])
