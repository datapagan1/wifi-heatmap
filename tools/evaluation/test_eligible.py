import unittest
from importlib.util import find_spec

from tools.evaluation.eligible import APART_NS, episodes, overlap

K = [[100, 0, 79.5], [0, 100, 59.5], [0, 0, 1]]


class EligibleTest(unittest.TestCase):
    @unittest.skipUnless(find_spec("numpy") and find_spec("scipy"), "Need NumPy and SciPy")
    def test_overlap_counts_only_what_both_really_see(self):
        import numpy as np

        wall, same = np.full((120, 160), 2.0), np.eye(4)
        self.assertEqual(overlap(wall, wall, same, K), 1)
        aside = same.copy()
        aside[0, 3] = 1.6  # half of the 3.2 m wide view
        self.assertAlmostEqual(overlap(wall, wall, aside, K), 0.5, delta=0.1)
        self.assertEqual(overlap(wall, wall + 0.1, same, K), 0)  # another surface
        self.assertEqual(overlap(wall * 4, wall * 4, same, K), 0)  # too far
        holes = wall.copy()
        holes[:, 80:] = 0  # an unseen half still counts in the denominator, both ways
        self.assertAlmostEqual(overlap(wall, holes, same, K), 0.5, delta=0.1)
        self.assertEqual(overlap(wall, holes, same, K), overlap(holes, wall, same, K))

    @unittest.skipUnless(find_spec("numpy") and find_spec("scipy"), "Need NumPy and SciPy")
    def test_every_depth_must_lie_within_the_range(self):
        import numpy as np

        same, back = np.eye(4), np.eye(4)
        back[2, 3] = -0.2  # b stands 20 cm further away from the same wall
        for near, moved, shared in ((2.0, back, True), (5.9, back, False), (0.5, back, False)):
            wall = np.full((120, 160), near)
            self.assertEqual(overlap(wall, wall + 0.2, moved, K) > 0.8, shared)
        for first, second in ((5.98, 6.01), (0.61, 0.59), (2.0, 2.05 + 1e-9), (0.6, 0.6)):
            pair = (np.full((120, 160), z) for z in (first, second))
            self.assertEqual(overlap(*pair, same, K), 0)

    def test_neighbouring_pairs_are_one_return(self):
        times = [n * APART_NS // 10 for n in range(100)]
        self.assertEqual(episodes([], times), [])
        self.assertEqual(episodes([(1, 31), (0, 30)], times), [[(0, 30), (1, 31)]])
        self.assertEqual(len(episodes([(0, 30), (0, 60)], times)), 2)  # a third time here
        chain = [(0, 30), (16, 46), (8, 38)]  # joined by the last one
        self.assertEqual(episodes(chain, times), [sorted(chain)])


if __name__ == "__main__":
    unittest.main()
