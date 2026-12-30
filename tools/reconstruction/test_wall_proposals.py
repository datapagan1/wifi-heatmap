import math
import unittest

from tools.reconstruction.wall_proposals import proposals


def wall_at_x(x, zlo, zhi, heights=(0.4, 0.8, 1.3)):
    return [(x, y, zlo + i * 0.1) for i in range(round((zhi - zlo) / 0.1) + 1) for y in heights]


class WallProposalTest(unittest.TestCase):
    def test_open_gap_stays_open_without_invented_door(self):
        points = wall_at_x(0, -2, -0.5) + wall_at_x(0, 0.5, 2)
        result = proposals(points, floor_y=0, route=((-1, 0), (1, 0)))
        self.assertEqual(len(result["walls_xz_m"]), 2)
        self.assertEqual(result["doors_xz_m"], [])
        self.assertEqual(result["route_rejected"], 0)
        for a, b in result["walls_xz_m"]:
            self.assertAlmostEqual(a[0], 0, places=7)
            self.assertAlmostEqual(b[0], 0, places=7)
            self.assertGreater(a[1] * b[1], 0)

    def test_route_veto_rejects_solid_crossing(self):
        points = wall_at_x(0, -2, 2)
        result = proposals(points, floor_y=0, route=((-1, 0), (1, 0)))
        self.assertEqual(result["walls_xz_m"], [])
        self.assertGreater(result["route_rejected"], 0)

    def test_single_height_and_floor_are_not_walls(self):
        points = wall_at_x(0, -2, 2, heights=(0.8,)) + wall_at_x(1, -2, 2, heights=(0,))
        self.assertEqual(proposals(points, floor_y=0)["walls_xz_m"], [])

    def test_oblique_metric_line_and_duplicate_invariance(self):
        points = [(i * 0.1, y, i * 0.1) for i in range(-15, 16) for y in (0.4, 0.8, 1.3)]
        a = proposals(points, floor_y=0)
        b = proposals(points * 4, floor_y=0)
        self.assertEqual(len(a["walls_xz_m"]), 1)
        self.assertEqual(a["support_cells"], b["support_cells"])
        for ends in (a["walls_xz_m"][0], b["walls_xz_m"][0]):
            for x, z in ends:
                self.assertAlmostEqual(x, z, places=7)
            self.assertAlmostEqual(math.dist(*ends), 3 * math.sqrt(2))
        self.assertEqual(a["proposals"][0]["height_bands"], 3)

    def test_invalid_configuration(self):
        with self.assertRaises(ValueError):
            proposals([], floor_y=0, max_gap=0)
        self.assertEqual(proposals([], floor_y=0)["walls_xz_m"], [])


if __name__ == "__main__":
    unittest.main()
