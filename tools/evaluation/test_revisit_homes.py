import copy
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.evaluation import revisit_homes as homes
from tools.evaluation.fixture import write_fixture
from tools.reconstruction import revisit_graph

NONE = dict(correct=0, imprecise=0, false=0, unscored=0)


def walks(split="development"):
    """Ten good walks per home: 20 points more recall, nothing applied in stress homes."""
    return [
        dict(
            layout=layout,
            seed=seed,
            unchanged=stress,
            walls=dict(
                harm=dict(precision=0.0, recall=0.0 if stress else -0.2), newly_closed_doors=[]
            ),
            score=dict(revisit_verdict=dict(accepted=dict(NONE), applied=dict(NONE))),
            strict_limits=dict(each_piece=True),
        )
        for layout, stress in homes.roster(split).items()
        for seed in homes.SEEDS
    ]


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

    def passed(self, *changes):
        """changes: (walk numbers, value, path to the value)"""
        rows = walks()
        for numbers, value, *path in changes:
            for n in numbers:
                target = rows[n]
                for key in path[:-1]:
                    target = target[key]
                target[path[-1]] = value
        return homes.summary(rows, "development")["passed"]

    def test_every_rule_can_fail_the_verdict(self):
        harm, match = ("walls", "harm"), ("score", "revisit_verdict")
        self.assertTrue(self.passed())
        self.assertTrue(self.passed((range(6), 0.06, *harm, "recall")))
        self.assertTrue(self.passed(([0], False, "strict_limits", "each_piece")))
        for change in (
            (range(7), 0.06, *harm, "recall"),
            (range(7), 0.06, *harm, "precision"),
            (range(60), -0.09, *harm, "recall"),
            ([0], [0], "walls", "newly_closed_doors"),
            ([0], 1, *match, "accepted", "false"),
            ([0], 1, *match, "accepted", "unscored"),
            ([119], 1, *match, "accepted", "unscored"),
            ([119], 1, *match, "applied", "correct"),
            ([119], False, "unchanged"),
        ):
            self.assertFalse(self.passed(change), change)
        with self.assertRaisesRegex(ValueError, "not scored"):
            self.passed(([0], float("nan"), *harm, "recall"))

    def test_only_the_complete_roster_is_judged(self):
        good = walks()
        self.assertEqual(len(good), 120)
        for rows in (good[:-1], good + good[-1:], good[1:] + good[:1], [good[0]] * 120):
            with self.assertRaisesRegex(ValueError, "agreed order"):
                homes.summary(rows, "development")
        with self.assertRaisesRegex(ValueError, "agreed order"):
            homes.summary(good, "heldout")

    def test_a_home_must_be_the_one_in_the_roster(self):
        try:
            import cv2  # noqa: F401
        except ImportError:
            self.skipTest("OpenCV required")
        small = patch.dict(homes.RENDERED, width=8, height=8)
        with tempfile.TemporaryDirectory() as temp, small:
            home = Path(temp) / "random-11000"
            good = write_fixture(
                home,
                8,
                8,
                textured=True,
                layout="random-11000",
                camera="walking-revisit",
                texture="material",
            )

            def read(stress=False, locked=None, **change):
                (home / "fixture.json").write_text(json.dumps(good | change))
                return homes.read_home(home, stress, locked)

            digest = read()[-1]
            self.assertEqual(read(locked=digest)[-1], digest)
            moved, renamed = copy.deepcopy(good["frames"]), copy.deepcopy(good["frames"])
            moved[1]["camera_to_anchor"][0][3] += 0.01
            renamed[1]["files"]["rgb"] = "frame-000.ppm"
            for change in (
                dict(stress=True),
                dict(locked="0" * 64),
                dict(layout="random-11001"),
                dict(partition_thickness_m=0),
                dict(geometry_seed=11001),
                dict(walls_xz_m=good["walls_xz_m"][1:]),
                dict(frames=[]),
                dict(frames=moved),
                dict(frames=renamed),
            ):
                with self.assertRaises(ValueError, msg=change):
                    read(**change)
            (home / "frame-001.ppm").write_bytes((home / "frame-000.ppm").read_bytes())
            with self.assertRaisesRegex(ValueError, "locked"):
                read(locked=digest)

    def test_each_strict_limit_counts(self):
        piece = dict(rms_harm=0.0, max_piece_harm=0.0)
        good = dict(
            absolute_harm=dict(
                position_m=dict(rms=0.0, p95=0.0, maximum=0.0), endpoint=dict(translation_m=0.0)
            ),
            fixed_reference_arc_pieces=dict(translation_m=piece, rotation_deg=dict(piece)),
            revisit_verdict=dict(accepted=NONE),
        )
        walls = dict(harm_passed=True)
        self.assertTrue(all(homes.limits(good, walls).values()))
        position, pieces = ("absolute_harm", "position_m"), "fixed_reference_arc_pieces"
        for failed, value, *path in (
            ("no_false_match", 1, "revisit_verdict", "accepted", "false"),
            ("no_false_match", 1, "revisit_verdict", "accepted", "unscored"),
            ("endpoint", 0.051, "absolute_harm", "endpoint", "translation_m"),
            ("endpoint", None, "absolute_harm", "endpoint"),
            ("rms", 0.021, *position, "rms"),
            ("p95", 0.051, *position, "p95"),
            ("maximum", 0.051, *position, "maximum"),
            ("pieces_rms", 0.011, pieces, "translation_m", "rms_harm"),
            ("pieces_rms", None, pieces, "rotation_deg", "rms_harm"),
            ("each_piece", 0.51, pieces, "rotation_deg", "max_piece_harm"),
        ):
            score = copy.deepcopy(good)
            target = score
            for key in path[:-1]:
                target = target[key]
            target[path[-1]] = value
            result = homes.limits(score, walls)
            self.assertEqual([k for k, ok in result.items() if not ok], [failed])
        self.assertFalse(homes.limits(good, dict(harm_passed=False))["walls_and_doors"])


if __name__ == "__main__":
    unittest.main()
