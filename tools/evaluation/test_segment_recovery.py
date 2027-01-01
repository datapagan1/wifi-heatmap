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
            self.assertLess(result["validation_camera_displacement_rms_m"], 0.12)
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

    def test_pooled_competitor_vetoes_without_refitting(self):
        for seed in range(10):
            result = simulate(seed, "pooled_competitor")
            self.assertEqual(result["status"], "ambiguous_consensus")
            self.assertEqual(result["ambiguity_source"], "pooled")
            self.assertNotIn("anchor_from_local", result)

    def test_origin_offset_cannot_hide_camera_displacement(self):
        import numpy as np
        from scipy.spatial.transform import Rotation

        from tools.evaluation.segment_recovery import Limits, distances, support

        reference = np.eye(4)
        other = np.eye(4)
        other[:3, :3] = Rotation.from_euler("z", 3, degrees=True).as_matrix()
        points = np.array([[0, 0, 0], [5, 0, 0]])
        t, r = distances(reference, np.array([other]), points)
        self.assertAlmostEqual(t[0], 10 * np.sin(np.deg2rad(1.5)))
        self.assertAlmostEqual(r[0], 3)
        self.assertFalse(support(reference, np.array([other]), Limits(), points)[0])

    def test_reexpressing_segment_origin_preserves_fit_and_decision(self):
        import numpy as np

        from tools.reconstruction.revisit_graph import exp_se3

        rng = np.random.default_rng(42)
        shift = exp_se3([5, -3, 1, 0.1, 0.2, -0.3])
        truth = exp_se3([1, 2, -1, 0.2, 0.1, -0.3])
        rows, shifted = [], []
        for i in range(10):
            anchor = exp_se3(rng.normal(0, 0.2, 6))
            local = exp_se3(rng.normal(0, 0.3, 6))
            link = truth @ exp_se3(rng.normal(0, 0.01, 6))
            relative = np.linalg.inv(anchor) @ link @ local
            rows.append(Evidence(i * 3, 50 + i * 3, i, anchor, local, relative))
            shifted.append(
                Evidence(i * 3, 50 + i * 3, i, anchor, np.linalg.inv(shift) @ local, relative)
            )
        original = consistent_candidates(rows[:6], rows[6:])
        changed = consistent_candidates(shifted[:6], shifted[6:])
        self.assertEqual(original["status"], "geometry_candidate_only")
        self.assertEqual(changed["status"], original["status"])
        self.assertEqual(changed["fit_groups"], original["fit_groups"])
        self.assertEqual(changed["validation_groups"], original["validation_groups"])
        np.testing.assert_allclose(
            changed["anchor_from_local"],
            np.array(original["anchor_from_local"]) @ shift,
            atol=1e-10,
        )
        self.assertAlmostEqual(
            changed["validation_camera_displacement_rms_m"],
            original["validation_camera_displacement_rms_m"],
        )
