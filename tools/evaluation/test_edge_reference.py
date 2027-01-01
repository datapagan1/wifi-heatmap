import math
import random
import unittest

from tools.evaluation import edge_reference


class EdgeReferenceTest(unittest.TestCase):
    def test_parallel_plane_has_same_axial_depth_across_rays(self):
        self.assertEqual(edge_reference.axial_bounds(2, 0, 0.4, 0), (2, 2))
        self.assertEqual(edge_reference.axial_bounds(2, 0.02, 0.4, 0), (1.98, 2.02))

    def test_extreme_normals_and_rays_attain_bounds(self):
        for radius, angle_deg in ((0.15, 5), (0.05, 10), (0, 20)):
            low, high = edge_reference.axial_bounds(2, 0.01, radius, angle_deg)
            theta = math.radians(angle_deg)
            best = min(theta, math.atan(radius))
            self.assertAlmostEqual(low, 1.99 / (math.cos(best) + radius * math.sin(best)))
            self.assertAlmostEqual(high, 2.01 / (math.cos(theta) - radius * math.sin(theta)))

    def test_all_random_admissible_intersections_contained(self):
        rng = random.Random(239)
        low, high = edge_reference.axial_bounds(3, 0.02, 0.15, 5)
        for _ in range(4000):
            theta = rng.uniform(0, math.radians(5))
            radius = rng.uniform(0, 0.15)
            azimuth = rng.uniform(0, math.tau)
            dot = math.cos(theta) + radius * math.sin(theta) * math.cos(azimuth)
            z = rng.uniform(2.98, 3.02) / dot
            self.assertLessEqual(low, z)
            self.assertLessEqual(z, high)

    def test_relative_error_preserves_ambiguity_and_sign(self):
        low, high = edge_reference.relative_error_bounds(2, (1.99, 2.01))
        self.assertLess(low, 0)
        self.assertGreater(high, 0)
        self.assertGreater(edge_reference.relative_error_bounds(2.1, (1.99, 2.01))[0], 0)
        self.assertLess(edge_reference.relative_error_bounds(1.9, (1.99, 2.01))[1], 0)

    def test_refuse_unusable_geometry(self):
        for values in (
            (1, 1, 0, 0),
            (1, -0.01, 0, 0),
            (1, 0, -0.1, 0),
            (1, 0, 0, 90),
            (1, 0, 1, 60),
            (float("nan"), 0, 0, 0),
        ):
            with self.assertRaises(ValueError):
                edge_reference.axial_bounds(*values)
        with self.assertRaises(ValueError):
            edge_reference.relative_error_bounds(0, (1, 2))

    def test_common_scale_can_cancel_but_absolute_scale_remains_wrong(self):
        result = edge_reference.relative_to_path(2.1, (2, 2), 0.63, 0.6, 0)
        self.assertAlmostEqual(result["depth_error"][0], 0.05)
        self.assertAlmostEqual(result["path_error"][0], 0.05)
        self.assertAlmostEqual(result["relative_depth_path_error"][0], 0)

    def test_relative_interval_conservatively_covers_placement_and_path_errors(self):
        result = edge_reference.relative_to_path(2, (1.98, 2.02), 0.6, 0.6, 0.01)
        low, high = result["relative_depth_path_error"]
        for z in (1.98, 2, 2.02):
            for travel in (0.59, 0.6, 0.61):
                actual = (2 / z) / (0.6 / travel) - 1
                self.assertLessEqual(low - 1e-12, actual)
                self.assertLessEqual(actual, high + 1e-12)
        self.assertEqual(edge_reference.classify((low, high), 0.03), "within")
        self.assertEqual(edge_reference.classify((low, high), 0.01), "inconclusive")

    def test_only_disjoint_bounds_exclude_common_scale(self):
        self.assertEqual(edge_reference.classify((0.031, 0.04), 0.03), "disjoint")
        self.assertEqual(edge_reference.classify((-0.03, 0.03), 0.03), "within")
        self.assertEqual(
            edge_reference.constant_overlap([(-0.02, 0.03), (0.01, 0.05)]), (0.01, 0.03)
        )
        self.assertIsNone(edge_reference.constant_overlap([(-0.02, 0), (0.01, 0.05)]))
        with self.assertRaises(ValueError):
            edge_reference.constant_overlap([(0, 0)])
