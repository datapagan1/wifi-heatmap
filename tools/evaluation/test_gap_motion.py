"""Gap veto preserves an unanchored segment; never an identity acceptance."""

import unittest
from importlib.util import find_spec

from tools.evaluation.gap_motion import (
    Config,
    candidate_consistency,
    gap_filter,
    initial_sigmas,
    simulate,
    timed_gap_filter,
)
from tools.reconstruction.eskf import ESKF


@unittest.skipUnless(find_spec("numpy") and find_spec("scipy"), "Need NumPy and SciPy")
class GapMotionTest(unittest.TestCase):
    def model(self, position_sigma=0.1):
        import numpy as np

        return ESKF(
            p=np.zeros(3),
            v=np.zeros(3),
            r=np.eye(3),
            ba=np.zeros(3),
            bg=np.zeros(3),
            cov=np.diag(np.repeat([position_sigma**2, 0.1**2, 0.01**2, 0.02**2, 0.003**2], 3)),
            gravity=[0, 0, -9.81],
            noise_density=[0.02, 0.002, 0, 0],
        )

    def test_incomplete_or_discontinuous_imu_unavailable(self):
        import numpy as np

        for samples, duration in (
            ([], 0.02),
            ([(0.02, [0, 0, 9.81], [0, 0, 0])], 0.04),
            ([(0.2, [0, 0, 9.81], [0, 0, 0])], 0.2),
        ):
            model = self.model()
            original = model.cov.copy()
            clone = gap_filter(model, samples, duration)
            self.assertIsNone(clone)
            np.testing.assert_array_equal(model.cov, original)
            self.assertEqual(
                candidate_consistency(clone, np.eye(4), np.eye(6))["status"], "imu_unavailable"
            )

    def test_read_only_and_shared_initial_position_cancels(self):
        import numpy as np

        samples = [(0.02, [0, 0, 9.81], [0, 0, 0])] * 10
        results = []
        for position_sigma in (0.1, 100):
            clone = gap_filter(self.model(position_sigma), samples, 0.2)
            before = (
                clone.model.p.copy(),
                clone.model.r.copy(),
                clone.model.cov.copy(),
                clone.cross.copy(),
            )
            report = candidate_consistency(clone, np.eye(4), np.eye(6) * 0.01)
            self.assertEqual(report["status"], "imu_consistent_only")
            self.assertFalse(report["applied"])
            after = (clone.model.p, clone.model.r, clone.model.cov, clone.cross)
            for original, current in zip(before, after, strict=True):
                np.testing.assert_array_equal(original, current)
            results.append(report["position_sigma_m"])
        np.testing.assert_allclose(*results, atol=1e-8)

    def test_short_gap_rejects_large_alias_but_long_gap_not_proof(self):
        for seed in range(5):
            short = simulate(seed, Config(duration_s=0.5))
            self.assertEqual(short["twin"]["status"], "imu_veto")
            self.assertEqual(short["wrong_heading"]["status"], "imu_veto")
            self.assertFalse(short["correct"]["applied"])
        longer = simulate(0, Config(duration_s=8))
        self.assertEqual(longer["twin"]["status"], "imu_consistent_only")
        self.assertFalse(longer["twin"]["applied"])

    def test_exact_timestamp_coverage_and_verified_clock(self):
        import numpy as np

        t = 1_000_000_000
        mid = t + 20_000_000
        end = mid + 20_000_000
        a, w = [0, 0, 9.81], [0, 0, 0]
        exact = [(t, mid, a, w), (mid, end, a, w)]
        clone = timed_gap_filter(self.model(), exact, t, end, clock_verified=True)
        self.assertIsNotNone(clone)
        np.testing.assert_allclose(clone.model.p, np.zeros(3), atol=1e-10)
        for intervals, verified in (
            (exact, False),
            (exact, 1),
            ([(t, mid, a, w), (mid + 1, end, a, w)], True),
            ([(t, mid, a, w), (mid - 1, end, a, w)], True),
            (list(reversed(exact)), True),
            (exact[:1], True),
            ([(t, mid, a, w), (mid, end, [0, 0, float("nan")], w)], True),
            ([(t, end + 1, a, w)], True),
        ):
            model = self.model()
            original = model.cov.copy()
            self.assertIsNone(timed_gap_filter(model, intervals, t, end, clock_verified=verified))
            np.testing.assert_array_equal(model.cov, original)

    def test_tilt_and_heading_priors_are_distinct(self):
        import numpy as np

        default = initial_sigmas(Config())
        np.testing.assert_allclose(default[6:9], np.deg2rad([2, 2, 2]))
        split = initial_sigmas(Config(tilt_sigma_deg=0.5, heading_sigma_deg=5))
        np.testing.assert_allclose(split[6:9], np.deg2rad([0.5, 0.5, 5]))
        np.testing.assert_array_equal(split[:6], default[:6])
        np.testing.assert_array_equal(split[9:], default[9:])
