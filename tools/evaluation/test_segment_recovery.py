"""Segment alignment isolates geometry and deliberately does not establish identity."""

import unittest
from importlib.util import find_spec

from tools.evaluation.segment_recovery import Evidence, consistent_candidates, simulate


@unittest.skipUnless(find_spec("numpy") and find_spec("scipy"), "Need NumPy and SciPy")
class SegmentRecoveryTest(unittest.TestCase):
    def test_overlap_with_outliers(self):
        for seed in range(10):
            result = simulate(seed, "overlap")
            self.assertEqual(result["status"], "geometry_candidate_only")
            self.assertLess(result["truth_translation_error_m"], 0.08)
            self.assertLess(result["truth_rotation_error_deg"], 2.0)
            self.assertFalse(result["applied"])
            self.assertTrue(set(result["fit_groups"]).isdisjoint(result["validation_groups"]))

    def test_scattered_and_ambiguous_evidence_is_refused(self):
        for seed in range(10):
            self.assertEqual(simulate(seed, "no_overlap")["status"], "no_consensus")
            self.assertEqual(simulate(seed, "ambiguous_twins")["status"], "ambiguous_consensus")

    def test_coherent_false_place_is_not_proof_of_identity(self):
        for seed in range(3):
            result = simulate(seed, "coherent_alias")
            self.assertEqual(result["status"], "geometry_candidate_only")
            self.assertGreater(result["truth_translation_error_m"], 1.8)
            self.assertLess(result["validation_translation_rms_m"], 0.12)
            self.assertFalse(result["applied"])

    def test_independence_is_required_before_geometry(self):
        import numpy as np

        identity = np.eye(4)
        one = Evidence(0, 0, 0, identity, identity, identity)
        duplicate_group = Evidence(3, 3, 0, identity, identity, identity)
        adjacent = Evidence(1, 3, 1, identity, identity, identity)
        for other in (one, duplicate_group, adjacent):
            with self.assertRaises(ValueError):
                consistent_candidates([one], [other])

    def test_missing_evidence_preserves_unanchored_state(self):
        result = consistent_candidates([], [])
        self.assertEqual(result["status"], "insufficient_evidence")
        self.assertNotIn("anchor_from_local", result)
        self.assertFalse(result["applied"])

    def test_fit_competitor_cannot_be_erased_by_validation(self):
        for case in ("fit_competitor_6_3", "fit_competitor_scattered", "fit_competitor_weak_alias"):
            for seed in range(10):
                result = simulate(seed, case)
                self.assertEqual(result["status"], "ambiguous_consensus")
                self.assertEqual(result["ambiguity_source"], "fit")
                self.assertNotIn("anchor_from_local", result)

    def test_validation_can_veto_but_not_select_an_alternative(self):
        for seed in range(10):
            result = simulate(seed, "validation_competitor")
            self.assertEqual(result["status"], "ambiguous_consensus")
            self.assertEqual(result["ambiguity_source"], "validation")
            self.assertNotIn("anchor_from_local", result)
