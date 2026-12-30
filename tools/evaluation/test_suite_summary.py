import copy
import unittest

from tools.evaluation.homes import DEVELOPMENT_SEEDS, random_definition
from tools.evaluation.suite_summary import summarize


def synthetic_scores():
    surfaces, plans = [], []
    for i, seed in enumerate(DEVELOPMENT_SEEDS):
        layout = f"random-{seed}"
        provenance = dict(
            layout=layout,
            fixture_sha256=f"{i:064x}",
            partition_thickness_m=random_definition(seed)["default_thickness_m"],
            condition=dict(
                width=64,
                height=48,
                furnished=False,
                textured=False,
                flat=False,
                split="development",
                generator_version=1,
                sampling_profile="distributed",
            ),
        )
        surfaces.append(
            dict(
                **provenance,
                sample_voxel_m=0.05,
                thresholds=[
                    dict(
                        threshold_m=0.1,
                        precision=dict(fraction=None if i == 0 else 0.7 + i * 0.01),
                        visible_coverage=dict(fraction=i * 0.1),
                    )
                ],
            )
        )
        plans.append(
            dict(
                **provenance,
                tolerance_m=0.15,
                angle_tolerance_deg=15,
                sample_spacing_m=0.025,
                wall_precision=dict(fraction=0.9),
                wall_recall=dict(fraction=i * 0.1),
                predicted_to_truth_length_ratio=0.5 + i * 0.1,
                excess_wall_length_m=i,
                doors=dict(precision=None, recall=0),
                opening_obstruction=[
                    dict(any_crossing=i == 2, interior_covered_fraction=0.5 if i == 2 else 0)
                ],
                path_crossing_walls=i,
            )
        )
    return surfaces, plans


class SuiteSummaryTest(unittest.TestCase):
    def test_per_home_worst_and_undefined(self):
        s, p = synthetic_scores()
        r = summarize("development", s, p)
        self.assertEqual(len(r["homes"]), 6)
        precision = r["surface_summary"][0]["precision"]
        self.assertEqual(precision["undefined"], 1)
        self.assertEqual(precision["worst_home"], "random-11001")
        self.assertEqual(r["surface_summary"][0]["visible_coverage"]["worst_value"], 0)
        self.assertEqual(r["plan_summary"]["door_precision"]["undefined"], 6)
        self.assertEqual(r["plan_summary"]["obstructed_openings"]["worst_home"], "random-11002")
        self.assertEqual(r["plan_summary"]["path_crossings"]["worst_value"], 5)
        self.assertEqual(r["plan_summary"]["absolute_length_ratio_error"]["worst_value"], 0.5)
        self.assertIsNone(summarize("development", s)["plan_summary"])

    def test_missing_duplicate_or_wrong_split(self):
        s, _ = synthetic_scores()
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            summarize("development", s[:-1])
        with self.assertRaisesRegex(ValueError, "duplicate"):
            summarize("development", s + [s[0]])
        with self.assertRaisesRegex(ValueError, "Unknown"):
            summarize("heldout", s)

    def test_mixed_conditions_settings_and_fixture_refused(self):
        s, p = synthetic_scores()
        a = copy.deepcopy(s)
        a[0]["condition"]["flat"] = True
        with self.assertRaisesRegex(ValueError, "Mixed render"):
            summarize("development", a)
        a = copy.deepcopy(s)
        a[0]["condition"]["sampling_profile"] = "edges"
        with self.assertRaisesRegex(ValueError, "Mixed render"):
            summarize("development", a)
        a = copy.deepcopy(s)
        a[0]["condition"]["illumination_profile"] = "gradient"
        with self.assertRaisesRegex(ValueError, "Mixed render"):
            summarize("development", a)
        a = copy.deepcopy(s)
        a[0]["condition"]["camera_profile"] = "walking"
        with self.assertRaisesRegex(ValueError, "Mixed render"):
            summarize("development", a)
        a = copy.deepcopy(s)
        a[0]["condition"]["texture_profile"] = "material"
        with self.assertRaisesRegex(ValueError, "Material profile requires texture"):
            summarize("development", a)
        a = copy.deepcopy(s)
        a[0]["thresholds"][0]["threshold_m"] = 0.2
        with self.assertRaisesRegex(ValueError, "Mixed surface"):
            summarize("development", a)
        p[0]["fixture_sha256"] = "f" * 64
        with self.assertRaisesRegex(ValueError, "fixtures differ"):
            summarize("development", s, p)


if __name__ == "__main__":
    unittest.main()
