import unittest

from tools.evaluation import revisit_homes
from tools.evaluation.revisit_native_homes import summary


def homes():
    return [
        dict(
            layout=layout,
            seed=None,
            unchanged=stress,
            limits=dict(no_false_match=True, rms=True, each_piece=True),
            score=dict(revisit_verdict=dict(applied=dict(correct=0))),
        )
        for layout, stress in revisit_homes.roster("development").items()
    ]


class NativeHomesTest(unittest.TestCase):
    def verdict(self, home, **changes):
        rows = homes()
        for name, value in changes.items():
            target = rows[home]["limits"] if name in rows[home]["limits"] else rows[home]
            target[name] = value
        result = summary(rows, "development")
        return result["passed"], not result["strict_failures"]

    def test_every_home_must_hold_every_limit(self):
        self.assertEqual(self.verdict(0), (True, True))
        self.assertEqual(self.verdict(0, rms=False), (False, False))
        self.assertEqual(self.verdict(0, each_piece=False), (True, False))
        self.assertEqual(self.verdict(0, no_false_match=False), (False, False))

    def test_a_stress_home_must_stay_as_it_is(self):
        applied = dict(revisit_verdict=dict(applied=dict(correct=1)))
        for change in (dict(unchanged=False), dict(no_false_match=False), dict(score=applied)):
            self.assertEqual(self.verdict(11, **change), (False, False))

    def test_only_the_complete_roster_is_judged(self):
        with self.assertRaisesRegex(ValueError, "agreed order"):
            summary(homes()[:-1], "development")


if __name__ == "__main__":
    unittest.main()
