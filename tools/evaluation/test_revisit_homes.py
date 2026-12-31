import copy
import unittest

from tools.evaluation import revisit_homes as homes
from tools.reconstruction import revisit_graph


def row(stress=False, recall=-0.2, door=(), unchanged=False, false=0):
    return dict(
        layout="random-1",
        seed=0,
        stress=stress,
        walls=dict(harm=dict(precision=0.0, recall=recall), newly_closed_doors=list(door)),
        verdict=dict(unchanged=unchanged, false_accepted=false),
    )


class RevisitHomesTest(unittest.TestCase):
    def test_drift_has_the_measured_size_and_repeats(self):
        try:
            import numpy as np
        except ImportError:
            self.skipTest("NumPy required")
        truth = [np.eye(4) for _ in range(4001)]
        path = homes.drift(truth, [1, 2])
        self.assertEqual(path, homes.drift(truth, [1, 2]))
        self.assertNotEqual(path[1], homes.drift(truth, [1, 3])[1])
        self.assertEqual(path[0], np.eye(4).tolist())
        steps = np.array(
            [
                revisit_graph.log_se3(np.linalg.inv(np.array(b)) @ np.array(a))
                for a, b in zip(path, path[1:])
            ]
        )
        np.testing.assert_allclose(steps.mean(0), homes.MEAN, atol=0.0015)
        rms = np.sqrt((steps**2).mean(0))
        np.testing.assert_allclose(rms[:3], homes.SCALES.local_translation_m, rtol=0.05)
        np.testing.assert_allclose(rms[3:], homes.SCALES.local_rotation_rad, rtol=0.05)

    def test_every_rule_can_fail_the_verdict(self):
        good = [row() for _ in range(30)] + [row(stress=True, recall=0, unchanged=True)]
        self.assertTrue(homes.summary(good)["passed"])
        harmed = row(recall=0.06)
        self.assertTrue(homes.summary([harmed] * 3 + good[3:])["passed"])
        for rows in (
            [harmed] * 4 + good[4:],
            [row(door=[0])] + good[1:],
            [row(false=1)] + good[1:],
            [row(recall=-0.09)] * 30 + good[30:],
            good[:30] + [row(stress=True, recall=0)],
        ):
            self.assertFalse(homes.summary(rows)["passed"])
        with self.assertRaisesRegex(ValueError, "ordinary and stress"):
            homes.summary(good[:30])

    def test_a_stress_home_must_stay_as_it_is(self):
        none = dict(correct=0, imprecise=0, false=0, unscored=0)
        revisits = dict(accepted=none, applied=copy.copy(none))
        fine = dict(harm_passed=True)
        self.assertTrue(homes.walk_verdict(revisits, fine, True, True)["passed"])
        self.assertFalse(homes.walk_verdict(revisits, fine, False, True)["passed"])
        self.assertTrue(homes.walk_verdict(revisits, fine, False, False)["passed"])
        revisits["accepted"] = none | {"false": 1}
        self.assertFalse(homes.walk_verdict(revisits, fine, True, False)["passed"])


if __name__ == "__main__":
    unittest.main()
