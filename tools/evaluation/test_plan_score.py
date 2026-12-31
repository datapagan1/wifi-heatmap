import unittest

from tools.evaluation.fixture import DOORS, HELDOUT_DOORS, HELDOUT_PATH, HELDOUT_WALLS, PATH, WALLS
from tools.evaluation.plan_score import crosses, door_matches, plan_report, segment

ROUTE = [(x, z) for x, _, z in PATH]


class PlanScoreTest(unittest.TestCase):
    def test_exact_plan_and_reverse_endpoints(self):
        r = plan_report(WALLS, DOORS, ROUTE, [tuple(reversed(w)) for w in WALLS], DOORS)
        self.assertAlmostEqual(r["wall_precision"]["fraction"], 1)
        self.assertAlmostEqual(r["wall_recall"]["fraction"], 1)
        self.assertEqual(r["doors"]["recall"], 1)
        self.assertEqual(r["opening_obstruction"][0]["interior_covered_fraction"], 0)
        self.assertFalse(r["opening_obstruction"][0]["any_crossing"])
        self.assertEqual(r["path_crossing_walls"], 0)

    def test_heldout_topology_and_two_doors(self):
        route = [(x, z) for x, _, z in HELDOUT_PATH]
        r = plan_report(HELDOUT_WALLS, HELDOUT_DOORS, route, HELDOUT_WALLS, HELDOUT_DOORS)
        self.assertAlmostEqual(r["wall_precision"]["fraction"], 1)
        self.assertEqual(r["doors"]["matched"], 2)
        self.assertEqual(r["path_crossing_walls"], 0)
        self.assertTrue(all(not o["any_crossing"] for o in r["opening_obstruction"]))
        sealed = plan_report(
            HELDOUT_WALLS, HELDOUT_DOORS, route, HELDOUT_WALLS + [HELDOUT_DOORS[1]], HELDOUT_DOORS
        )
        self.assertEqual(sealed["path_crossing_walls"], 1)
        self.assertEqual(sum(o["any_crossing"] for o in sealed["opening_obstruction"]), 1)
        match = next(o for o in sealed["opening_obstruction"] if o["door"] == HELDOUT_DOORS[1])
        self.assertTrue(match["any_crossing"])

    def test_mirror_not_perfect(self):
        def mirrored(lines):
            return [tuple((1 - x, z) for x, z in w) for w in lines]

        r = plan_report(WALLS, DOORS, ROUTE, mirrored(WALLS), mirrored(DOORS))
        self.assertLess(r["wall_precision"]["fraction"], 1)
        self.assertLess(r["wall_recall"]["fraction"], 1)
        self.assertEqual(r["doors"]["recall"], 0)

    def test_duplicate_offset_walls_show_excess_length(self):
        copies = [
            tuple((x + dx, z + dz) for x, z in wall)
            for wall in WALLS
            for shift in (-0.12, -0.06, 0, 0.06, 0.12)
            for dx, dz in [(shift, 0) if wall[0][0] == wall[1][0] else (0, shift)]
        ]
        report = plan_report(WALLS, DOORS, ROUTE, copies, DOORS)
        self.assertAlmostEqual(report["wall_precision"]["fraction"], 1)
        self.assertAlmostEqual(report["wall_recall"]["fraction"], 1)
        self.assertAlmostEqual(report["predicted_to_truth_length_ratio"], 5)
        self.assertAlmostEqual(report["excess_wall_length_m"], 124)

    def test_a_declared_door_can_still_be_sealed(self):
        r = plan_report(WALLS, DOORS, ROUTE, WALLS + DOORS, DOORS)
        self.assertEqual(r["doors"]["recall"], 1)
        self.assertAlmostEqual(r["opening_obstruction"][0]["interior_covered_fraction"], 1)
        self.assertTrue(r["opening_obstruction"][0]["any_crossing"])
        self.assertEqual(r["path_crossing_walls"], 1)
        self.assertLess(r["wall_precision"]["fraction"], 1)

    def test_crossing_counts_even_perpendicular_to_opening(self):
        r = plan_report(WALLS, DOORS, ROUTE, WALLS + [((-1, 0.9), (1, 0.9))], DOORS)
        self.assertTrue(r["opening_obstruction"][0]["any_crossing"])
        self.assertEqual(r["opening_obstruction"][0]["interior_covered_fraction"], 0)
        self.assertEqual(r["path_crossing_walls"], 1)

    def test_empty_unknown_and_finite_lines(self):
        r = plan_report(WALLS, DOORS, ROUTE, [], [])
        self.assertIsNone(r["wall_precision"]["fraction"])
        self.assertEqual(r["wall_recall"]["fraction"], 0)
        self.assertIsNone(r["doors"]["precision"])
        self.assertEqual(r["doors"]["recall"], 0)
        self.assertFalse(crosses(((0, 0), (1, 0)), ((2, 0), (3, 0))))
        self.assertTrue(crosses(((0, 0), (2, 0)), ((1, 0), (3, 0))))
        with self.assertRaises(ValueError):
            segment(((0, 0), (0, 0)))

    def test_profile_exposes_threshold_cliff_without_changing_original_report(self):
        truth = [((0, 0), (3.5, 0))]
        predicted = [((0, 0.151), (3.5, 0.151))]
        baseline = plan_report(truth, [], [], predicted, [])
        report = plan_report(truth, [], [], predicted, [], wall_profile=True)
        profile = report.pop("wall_distance_profile")
        self.assertEqual(report, baseline)
        for direction in ("precision", "recall"):
            found = profile[direction]
            self.assertEqual([x["fraction"] for x in found["thresholds"]], [0, 0, 0, 1, 1])
            self.assertAlmostEqual(found["mean_matched_distance_m"], 0.151)
            self.assertAlmostEqual(found["walls"][0]["mean_nearest_distance_m"], 0.151)
        improved = plan_report(truth, [], [], [((0, 0.142), (3.5, 0.142))], [], wall_profile=True)
        self.assertEqual(improved["wall_precision"]["fraction"], 1)
        self.assertAlmostEqual(
            improved["wall_distance_profile"]["precision"]["mean_matched_distance_m"], 0.142
        )

    def test_profile_weights_length_and_preserves_unmatched_denominators(self):
        truth = [((0, 0), (1, 0)), ((4, 0), (7, 0))]
        predicted = [((0, 0.04), (1, 0.04)), ((4, 0.24), (7, 0.24)), ((10, 0), (10, 2))]
        report = plan_report(truth, [], [], predicted, [], wall_profile=True)
        profile = report["wall_distance_profile"]["precision"]
        self.assertAlmostEqual(profile["total_m"], 6)
        self.assertAlmostEqual(profile["angle_eligible_m"], 4)
        self.assertAlmostEqual(profile["matched_within_30cm_m"], 4)
        self.assertAlmostEqual(profile["mean_matched_distance_m"], 0.19)
        self.assertAlmostEqual(profile["thresholds"][0]["fraction"], 1 / 6)
        self.assertAlmostEqual(profile["thresholds"][-1]["fraction"], 4 / 6)
        self.assertIsNone(profile["walls"][-1]["mean_nearest_distance_m"])
        empty = plan_report(truth, [], [], [], [], wall_profile=True)["wall_distance_profile"]
        self.assertIsNone(empty["precision"]["thresholds"][0]["fraction"])
        self.assertEqual(empty["recall"]["thresholds"][-1]["fraction"], 0)
        self.assertIsNone(empty["recall"]["mean_matched_distance_m"])

    def test_profile_nearest_distance_is_to_finite_segment(self):
        report = plan_report([((0, 0), (1, 0))], [], [], [((2, 0), (3, 0))], [], wall_profile=True)
        profile = report["wall_distance_profile"]["precision"]
        self.assertAlmostEqual(profile["mean_nearest_distance_m"], 1.5)
        self.assertEqual(profile["matched_within_30cm_m"], 0)
        self.assertIsNone(profile["mean_matched_distance_m"])
        self.assertEqual(profile["thresholds"][-1]["fraction"], 0)

    def test_door_matching_is_one_to_one(self):
        truth = [((0, 0), (1, 0)), ((0.2, 0), (1.2, 0))]
        predicted = [((0.1, 0), (1.1, 0)), ((0, 0), (1, 0))]
        r = door_matches(predicted, truth, 0.15)
        self.assertEqual(r["matched"], 2)
        r = door_matches(predicted, truth[:1], 0.15)
        self.assertEqual(r["matched"], 1)
        self.assertEqual(r["precision"], 0.5)


if __name__ == "__main__":
    unittest.main()
