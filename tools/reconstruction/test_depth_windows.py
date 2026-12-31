import importlib.util
import math
import unittest

from tools.reconstruction.depth_windows import combine, links, owners, solve, spans


class SpanTest(unittest.TestCase):
    def test_every_picture_is_covered_and_none_dropped(self):
        for count in (1, 15, 16, 17, 28, 29, 65, 500):
            windows = spans(count, 16, 4)
            self.assertEqual({p for w in windows for p in w}, set(range(count)))
            self.assertTrue(all(len(w) == min(count, 16) for w in windows))
            for a, b in zip(windows, windows[1:]):
                self.assertGreaterEqual(a.stop - b.start, 4)
        self.assertEqual(spans(20, 16, 4), [range(0, 16), range(4, 20)])
        for overlap in (0, 16):
            with self.assertRaises(ValueError):
                spans(20, 16, overlap)

    def test_each_picture_counts_once_from_the_middle_of_a_sized_window(self):
        windows = [range(0, 8), range(4, 12)]
        self.assertEqual(owners(windows, [0, 0], 12), [0] * 6 + [1] * 6)
        self.assertEqual(owners(windows, [None, 0], 12), [None] * 4 + [1] * 8)


@unittest.skipUnless(importlib.util.find_spec("numpy"), "Optional NumPy required")
class SizeTest(unittest.TestCase):
    windows = [range(0, 6), range(4, 10), range(8, 14)]

    def depths(self, *sizes):
        import numpy as np

        return [np.full((6, 3, 4), 2.0 * size) for size in sizes]

    def test_neighbours_give_a_window_its_size(self):
        depth, report = combine(self.windows, self.depths(1, 2, 0.5), [0, None, None], 14)
        found = [math.exp(-w["log_size"]) for w in report["windows"]]
        for value, expected in zip(found, (1, 0.5, 2)):
            self.assertAlmostEqual(value, expected)
        self.assertTrue(all(abs(d - 2).max() < 1e-9 for d in depth))
        self.assertEqual(sum(w["pictures_used"] for w in report["windows"]), 14)
        self.assertEqual([k["pictures"] for k in report["links"]], [2, 2])

    def test_a_window_nothing_reaches_has_no_depth(self):
        depths = self.depths(1, 2, 0.5)
        depths[2][:2] = 0  # the shared pictures have no usable depth
        depth, report = combine(self.windows, depths, [0, None, None], 14)
        self.assertIsNone(report["windows"][2]["log_size"])
        self.assertEqual([d is None for d in depth], [False] * 10 + [True] * 4)
        self.assertEqual(solve([None] * 3, links(self.windows, self.depths(1, 2, 0.5))), [None] * 3)

    def test_a_wrong_link_shows_only_with_a_second_path(self):
        found = links(self.windows, self.depths(1, 2, 0.5))
        found[1]["log_ratio"] += math.log(1.1)

        def left(sizes):
            return max(
                abs(k["log_ratio"] - sizes[k["windows"][0]] + sizes[k["windows"][1]]) for k in found
            )

        chain = solve([0, None, None], found)
        self.assertLess(left(chain), 1e-9)
        self.assertAlmostEqual(math.exp(chain[2]), 0.5 / 1.1)
        self.assertGreater(left(solve([0, None, math.log(0.5)], found)), 0.02)

    def test_extreme_depth_never_becomes_a_size(self):
        import numpy as np

        depths = [np.full((6, 3, 4), value, np.float32) for value in (1e30, 1e-30, 1)]
        depth, report = combine(self.windows, depths, [None, None, 0], 14)
        self.assertEqual([w["log_size"] is None for w in report["windows"]], [True, True, False])
        self.assertTrue(all(math.isfinite(k["log_ratio"]) for k in report["links"]))
        self.assertEqual([d is None for d in depth], [True] * 8 + [False] * 6)

    def test_a_broken_window_passes_no_size_on(self):
        def link(i, j, ratio):
            return dict(windows=[i, j], log_ratio=ratio)

        huge = math.log(1e8)
        self.assertEqual(solve([huge, None], [link(0, 1, huge)]), [None, None])
        self.assertEqual(solve([math.nan, None], [link(0, 1, 0)]), [None, None])
        first, *others = solve([0, None, None], [link(0, 1, huge), link(1, 2, -huge)])
        self.assertAlmostEqual(first, 0)
        self.assertEqual(others, [None, None])

    def test_a_picture_counts_once_whatever_its_pixels(self):
        depths = self.depths(1, 1, 1)
        depths[1][0] = 0
        depths[1][0, 0, 0], depths[1][1] = 1.0, 4.0  # one pixel says 2, a full picture says 1/2
        found = links(self.windows, depths)[0]
        self.assertAlmostEqual(found["log_ratio"], 0)
        self.assertAlmostEqual(found["spread_between_pictures"], math.log(4))
        self.assertEqual((found["pictures"], found["pixels"]), (2, 13))


if __name__ == "__main__":
    unittest.main()
