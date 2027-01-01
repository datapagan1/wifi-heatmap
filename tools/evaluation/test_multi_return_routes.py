import math
import unittest

from tools.evaluation import fixture
from tools.evaluation import multi_return_routes as routes


class MultiReturnRoutesTest(unittest.TestCase):
    def test_exact_nested_prefixes_distinct_waypoints_and_separation(self):
        for seed in routes.DEVELOPMENT_SEEDS:
            full, pairs = routes.route(seed, 4)
            self.assertEqual(len({p["waypoint"] for p in pairs}), 4)
            self.assertEqual(len({full[p["earlier_key"]][0] for p in pairs}), 4)
            for n in routes.RETURN_COUNTS:
                keys, designated = routes.route(seed, n)
                self.assertEqual(keys, full[: len(keys)])
                self.assertEqual(designated, pairs[:n])
                for pair in designated:
                    earlier, later = pair["earlier_key"], pair["later_key"]
                    self.assertGreaterEqual(later - earlier, routes.MIN_SEPARATION_S)
                    self.assertEqual(keys[earlier][0], keys[later][0])
                    self.assertAlmostEqual((keys[later][1] - keys[earlier][1]) % 360, 10)
                    self.assertAlmostEqual(keys[earlier][2], keys[later][2])
                self.assertTrue(
                    all(
                        b["later_key"] - a["later_key"] >= 20
                        for a, b in zip(designated, designated[1:])
                    )
                )

    def test_no_shortcuts_and_native_timing(self):
        for seed in routes.DEVELOPMENT_SEEDS:
            keys, _ = routes.route(seed, 4)
            definition = fixture.layout_definition(f"random-{seed}")
            self.assertEqual(
                keys[: len(fixture.frame_poses(definition, "walking"))],
                fixture.frame_poses(definition, "walking"),
            )
            for a, b in zip(keys, keys[1:]):
                self.assertLessEqual(math.dist(a[0], b[0]), 0.30 + 1e-8)
                self.assertLessEqual(abs((b[1] - a[1] + 180) % 360 - 180), 30 + 1e-8)
            native = list(routes.native_schedule(keys))
            self.assertEqual([row[1:] for row in native[::30]], keys)
            self.assertEqual(len(native), 30 * (len(keys) - 1) + 1)
            self.assertTrue(
                all(33_333_333 <= b[0] - a[0] <= 33_333_334 for a, b in zip(native, native[1:]))
            )

    def test_rough_repeat_counts_show_forward_pass_confound(self):
        expected = ((3, 38, 76), (5, 45, 92), (3, 41, 83))
        for seed, row in zip(routes.DEVELOPMENT_SEEDS, expected, strict=True):
            actual = tuple(
                routes.record(seed, n)["rough_first_pass_repeat_key_count"]
                for n in routes.RETURN_COUNTS
            )
            self.assertEqual(actual, row)
        # Multiple earlier matching keys count one later key; yaw wraps at zero.
        initial = [((0, 0, 0), 359, 0), ((0, 0, 0), 2, 0)]
        keys = initial + [((10, 0, 0), 0, 0)] * 19 + [((0.2, 0, 0), 1, 0)]
        self.assertEqual(routes.rough_repeat_keys(initial, keys), 1)

    def test_heldout_and_unknown_count_refused(self):
        with self.assertRaises(ValueError):
            routes.route(21000, 4)
        with self.assertRaises(ValueError):
            routes.route(routes.DEVELOPMENT_SEEDS[0], 3)
