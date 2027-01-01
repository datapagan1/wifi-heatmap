"""Numerical tests for the unknown-depth epipolar pilot."""

import unittest
from importlib.util import find_spec

from tools.evaluation.stereo_epipolar import Experiment, experiment


@unittest.skipUnless(find_spec("numpy") and find_spec("scipy"), "Need NumPy and SciPy")
class StereoEpipolarTest(unittest.TestCase):
    def test_jitter_posterior_helps_independent_tracks(self):
        for seed in range(3):
            result = experiment(seed, config=Experiment(jitter_ms=3.0))
            self.assertEqual(result["status"], "estimated")
            metrics = result["metrics"]
            self.assertLess(metrics["frame"]["vertical_rms_px"], 0.1)
            self.assertLess(
                metrics["frame"]["vertical_rms_px"], metrics["global"]["vertical_rms_px"] / 4
            )
            self.assertLess(
                metrics["frame"]["depth_median_absolute_error_m"],
                metrics["global"]["depth_median_absolute_error_m"],
            )

    def test_small_vertical_residual_does_not_certify_depth(self):
        config = Experiment(jitter_ms=1.0)
        clean = experiment(0, config=config)["metrics"]["frame"]
        shifted = experiment(0, config=Experiment(jitter_ms=1.0, horizontal_shift_px=0.5))[
            "metrics"
        ]["frame"]
        self.assertEqual(clean["vertical_rms_px"], shifted["vertical_rms_px"])
        self.assertGreater(
            shifted["depth_median_absolute_error_m"], 2 * clean["depth_median_absolute_error_m"]
        )

    def test_insufficient_rotation_is_refused(self):
        for motion in ("stationary", "yaw_only"):
            self.assertEqual(experiment(0, motion)["status"], "unobservable")
