import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

from tools.evaluation.stereo_matcher_quality import evaluate, matched_pair, pair_gate, quality


class MatcherGateTest(unittest.TestCase):
    def test_exact_five_percentage_point_cap_and_missing_denominator(self):
        base = dict(all_intervals=120, accepted=20, correct=18, wrong=2)
        guided = dict(all_intervals=120, accepted=40, correct=34, wrong=6)
        self.assertTrue(pair_gate(base, guided)["clear_gain"])
        guided.update(correct=33, wrong=7)
        self.assertFalse(pair_gate(base, guided)["clear_gain"])
        self.assertIsNone(
            pair_gate(dict(all_intervals=120, accepted=0, correct=0, wrong=0), guided)[
                "accepted_wrong_share_within_cap"
            ]
        )
        self.assertFalse(
            pair_gate(base, dict(all_intervals=120, accepted=20, correct=18, wrong=2))["clear_gain"]
        )

    def test_mismatched_frozen_camera_source_is_refused(self):
        from tools.evaluation.stereo_matcher_quality import GUIDED, WINDOW

        base = dict(
            timestamps_ns=list(range(121)),
            camera_source_sha256={"image": "same"},
            calibration_sha256="calib",
            camera_to_imu=[],
            window=WINDOW.copy(),
            opencv="5",
        )
        guided = dict(base, stereo_matching=GUIDED.copy())
        matched_pair(base, guided)
        with self.assertRaisesRegex(ValueError, "Unmatched frozen input"):
            matched_pair(base, dict(guided, camera_source_sha256={"image": "different"}))


@unittest.skipUnless(
    importlib.util.find_spec("numpy") and importlib.util.find_spec("scipy"), "Requires numpy/scipy"
)
class MetricQualityTest(unittest.TestCase):
    def test_locked_pair_report_requires_both_distinct_sources(self):
        import numpy as np

        from tools.evaluation.stereo_matcher_quality import GUIDED, WINDOW
        from tools.reconstruction.tumvi import POSE_HEADER

        with tempfile.TemporaryDirectory() as temp:

            def fixture(sequence):
                folder = Path(temp) / str(sequence)
                folder.mkdir()
                start = 1_000_000_000 + sequence * 100_000_000_000
                stamps = [start + i * 250_000_000 for i in range(121)]
                reference = folder / "reference.csv"
                reference.write_text(
                    ",".join(POSE_HEADER)
                    + "\n"
                    + "\n".join(f"{start + i * 10_000_000},0,0,0,1,0,0,0" for i in range(3001))
                )

                def estimate(count):
                    return dict(
                        schema_version=1,
                        coordinate_frame="left camera",
                        timestamps_ns=stamps,
                        camera_to_imu=np.eye(4).tolist(),
                        calibration_sha256="calibration",
                        camera_source_sha256={"image": str(sequence)},
                        opencv="5",
                        window=WINDOW.copy(),
                        edges=[
                            dict(
                                previous_ns=a,
                                current_ns=b,
                                transform_current_from_previous=np.eye(4).tolist()
                                if i < count
                                else None,
                            )
                            for i, (a, b) in enumerate(zip(stamps, stamps[1:]))
                        ],
                    )

                base = folder / "base.json"
                guided = folder / "guided.json"
                base.write_text(json.dumps(estimate(1)))
                guided.write_text(json.dumps(dict(estimate(2), stereo_matching=GUIDED)))
                return base, guided, reference

            a, b = fixture(1), fixture(2)
            from tools.reconstruction.tumvi import identity

            clock = {}
            for i, paths in enumerate((a, b)):
                estimate = json.loads(paths[0].read_text())
                clock[str(i)] = dict(
                    source_sha256=["imu", identity(paths[2])],
                    window_ns=[estimate["timestamps_ns"][0], estimate["timestamps_ns"][-1]],
                    best_shift_ms=0.0,
                    block_bootstrap_p025_p975_ms=[0.0, 0.0],
                )
            result = evaluate([a, b], clock)
            self.assertTrue(result["clear_gain"])
            for pair in result["pairs"]:
                self.assertEqual(pair["guided"]["correct"], 2)
                self.assertFalse(pair["guided"]["sustained_metric_coverage"])
                self.assertEqual(pair["guided"]["correct_fraction"], 2 / 120)
            clock["0"].update(best_shift_ms=3.0, block_bootstrap_p025_p975_ms=[2.5, 4.0])
            unstable = evaluate([a, b], clock)
            self.assertTrue(unstable["primary_clear_gain"])
            self.assertFalse(unstable["clear_gain"])
            self.assertEqual(unstable["verdict"], "not_decided")
            self.assertEqual(
                [r["reference_timestamp_add_ns"] for r in unstable["pairs"][0]["sensitivity"]],
                [-4000000, -3000000, 3000000, 4000000],
            )
            self.assertTrue(all("refused" in r for r in unstable["pairs"][0]["sensitivity"]))
            with self.assertRaisesRegex(ValueError, "distinct"):
                evaluate([a, a], clock)

    def test_translation_rotation_and_missing_count_against_all_intervals(self):
        import numpy as np
        from scipy.spatial.transform import Rotation

        t = np.array([1_000_000_000 + i * 10_000_000 for i in range(6)], dtype=np.int64)
        truth = np.zeros((len(t), 7))
        truth[:, 3] = 1.0
        good = np.eye(4)
        good[0, 3] = 0.029
        good[:3, :3] = Rotation.from_euler("x", 1.49, degrees=True).as_matrix()
        wrong_t = good.copy()
        wrong_t[0, 3] = 0.031
        wrong_r = good.copy()
        wrong_r[:3, :3] = Rotation.from_euler("x", 1.51, degrees=True).as_matrix()
        transforms = [good, None, None, wrong_t, wrong_r]
        estimate = dict(
            schema_version=1,
            coordinate_frame="left camera",
            timestamps_ns=t.tolist(),
            camera_to_imu=np.eye(4).tolist(),
            edges=[
                dict(
                    previous_ns=int(a),
                    current_ns=int(b),
                    transform_current_from_previous=None if m is None else m.tolist(),
                )
                for a, b, m in zip(t, t[1:], transforms)
            ],
        )
        result = quality(estimate, t, truth)
        self.assertEqual(
            (
                result["all_intervals"],
                result["accepted"],
                result["correct"],
                result["wrong"],
                result["missing"],
            ),
            (5, 3, 1, 2, 2),
        )
        self.assertEqual(result["correct_fraction"], 0.2)
        self.assertEqual(result["accepted_wrong_fraction"], 2 / 3)
        self.assertEqual(result["longest_missing_s"], 0.02)
        self.assertEqual(
            [r["correct"] for r in result["per_interval"]], [True, False, False, False, False]
        )
        self.assertAlmostEqual(result["rotation_deg"]["maximum"], 1.51)
        self.assertIsNone(result["per_interval"][1]["translation_m"])
