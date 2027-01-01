import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from tools.evaluation.cid_sims_visibility import (
    classify,
    reconstruct,
    separated_votes,
    snapped_bounds,
    votes,
)

try:
    import numpy as np
except ImportError:
    np = None


@unittest.skipIf(np is None, "optional NumPy")
class VisibilityTest(unittest.TestCase):
    def vote(self, depth, z=2.0, x=0, y=0):
        c, v = votes(
            np.asarray([[x, y, z]], float),
            np.asarray(depth, dtype=np.uint16),
            [4, 4, 2, 2],
            np.zeros(4),
            np.eye(3),
            np.zeros(3),
        )
        return bool(c[0]), bool(v[0])

    def test_corner_near_occlusion_and_missing_are_not_free_space(self):
        depth = np.full((5, 5), 3000)
        self.assertEqual(self.vote(depth), (False, True))
        depth[1, 1] = 2000
        self.assertEqual(self.vote(depth), (True, False))
        depth[1, 1] = 1000
        self.assertEqual(self.vote(depth), (False, False))
        depth[:] = 0
        depth[1:3, 1:3] = 3000
        self.assertEqual(self.vote(depth), (False, False))
        depth[3, 3] = 3000
        self.assertEqual(self.vote(depth), (False, True))

    def test_range_dependent_tolerance_and_image_border(self):
        depth = np.full((5, 5), 5850)
        self.assertEqual(self.vote(depth, z=5.65), (True, False))
        self.assertEqual(self.vote(depth, z=2), (False, True))
        self.assertEqual(self.vote(depth, z=6.01), (False, False))
        depth[:] = 3000
        self.assertEqual(self.vote(depth, x=-1.0, y=-1.0), (False, False))  # 4 valid at corner
        self.assertEqual(self.vote(depth, x=-1.5), (False, False))  # projected centre out

    def test_exact_pair_not_first_centre_and_conflict_veto(self):
        # Both endpoints near first centre but 30 cm apart from each other.
        centres = [[0, 0, 0], [-0.15, 0, 0], [0.15, 0, 0], [0.151, 0, 0], [-0.151, 0, 0]]
        c = np.array([[1, 0, 1], [1, 0, 0], [1, 0, 0], [0, 0, 0], [0, 0, 0]], bool)
        v = np.array([[0, 0, 0], [0, 0, 0], [0, 0, 0], [1, 1, 0], [1, 1, 0]], bool)
        np.testing.assert_array_equal(separated_votes(c, centres), [True, False, False])
        result = classify(c, v, centres)
        np.testing.assert_array_equal(result["corroborated"], [False, False, False])
        np.testing.assert_array_equal(result["vetoed"], [True, True, False])
        np.testing.assert_array_equal(result["unverified"], [False, False, True])
        np.testing.assert_array_equal(result["conflict"], [True, False, False])
        np.testing.assert_array_equal(separated_votes(c[:2], centres[:2]), [False, False, False])

    def test_corroborated_preserves_order_and_only_existing_points(self):
        centres = [[0, 0, 0], [0.21, 0, 0]]
        c = np.array([[1, 0, 1], [1, 1, 1]], bool)
        masks = classify(c, np.zeros_like(c), centres)
        np.testing.assert_array_equal(masks["corroborated"], [True, False, True])
        np.testing.assert_array_equal(masks["unverified"], [False, True, False])
        with self.assertRaises(ValueError):
            classify(c, c, centres)

    def test_bounds_no_truth_and_refusal(self):
        lo, hi = snapped_bounds([-0.11, 0.13, 1.01], [0.15, 0.16, 1.41])
        np.testing.assert_allclose(lo, [-0.5, -0.2, 0.7])
        np.testing.assert_allclose(hi, [0.5, 0.5, 1.8])
        with self.assertRaises(ValueError):
            snapped_bounds([0, 0, 0], [1000, 1000, 1000])

    def test_development_pipeline_keeps_crossings_and_counts(self):
        # A compact fronto-parallel wall seen from three distinct poses; no reference input.
        k = [1600, 1600, 319.5, 239.5]
        d = np.zeros(4)
        depth = np.full((480, 640), 1500, dtype=np.uint16)
        poses = np.array([[-0.21, 0, 0], [0, 0, 0], [0.21, 0, 0]])
        selected = [(1, "1", "1"), (2, "2", "2"), (3, "3", "3")]
        with patch.multiple(
            "tools.evaluation.cid_sims_visibility",
            selection=Mock(return_value=selected),
            calibration=Mock(return_value=(k, d)),
            read_poses=Mock(return_value=(None, None)),
            interpolate_poses=Mock(return_value=(np.repeat(np.eye(3)[None], 3, axis=0), poses)),
            read_depth=Mock(return_value=(depth, "test")),
        ):
            results, report = reconstruct(
                Path("unused"), {"calibration.yaml": b"", "groundtruth.txt": b""}
            )
        self.assertGreater(len(results["seen2"]), 0)
        self.assertGreater(len(results["corroborated"]), 0)
        self.assertGreater(len(results["seen3"]), 0)
        self.assertEqual(len(results["vetoed"]), 0)
        self.assertEqual(
            len(results["seen2"]),
            sum(len(results[k]) for k in ("corroborated", "vetoed", "unverified")),
        )
        self.assertTrue(report["same_frames_built_surface"])
        np.testing.assert_allclose(results["seen2"][:, 2], 1.5, atol=1e-6)
        self.assertTrue(
            set(map(tuple, results["shared_seen3_corroborated"]))
            <= set(map(tuple, results["seen3"]))
        )
