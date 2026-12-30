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
