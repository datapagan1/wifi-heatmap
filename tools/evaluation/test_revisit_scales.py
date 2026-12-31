import unittest

from tools.evaluation.revisit_scales import diagnose
from tools.reconstruction.revisit_graph import exp_se3


class RevisitScaleTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import numpy as np
            import scipy.spatial.transform  # noqa: F401
        except ImportError:
            raise unittest.SkipTest("NumPy/SciPy unavailable") from None
        cls.np = np

    def fixture(self):
        times = [1_000_000_000 * (i + 1) for i in range(41)]
        refs = {t: self.np.eye(4) for t in times}
        keys = [
            dict(rgb_ns=t, camera_to_anchor=exp_se3([0.01 * i, 0, 0, 0.02 * i, 0, 0]))
            for i, t in enumerate(times)
        ]
        return keys, refs

    def test_constant_drift_retained_and_growth_visible(self):
        keys, refs = self.fixture()
        result = diagnose(keys, refs.get)
        loc = result["local"]
        self.assertEqual(loc["scored"], 40)
        self.np.testing.assert_allclose(
            loc["normalized_axis_mean"], [-0.01, 0, 0, -0.02, 0, 0], atol=1e-9
        )
        self.assertAlmostEqual(loc["local_translation_m_per_sqrt_s"], 0.01 / self.np.sqrt(3))
        self.assertAlmostEqual(loc["local_rotation_rad_per_sqrt_s"], 0.02 / self.np.sqrt(3))
        long = result["blocks"]["40"]["rows"][0]
        self.assertAlmostEqual(long["tangent"][3], -0.8)
        self.assertAlmostEqual(long["predicted_rotation_rms_rad"], 0.02 * self.np.sqrt(40))
        self.assertGreater(long["normalized_energy"], 100)

    def test_missing_endpoint_not_filled_and_schedule_unchanged(self):
        keys, refs = self.fixture()
        keys[1]["camera_to_anchor"] = None
        del refs[keys[4]["rgb_ns"]]
        result = diagnose(keys, refs.get)
        self.assertEqual(result["local"]["scheduled_intervals"], 40)
        self.assertEqual(result["local"]["scored"], 36)
        rows = result["blocks"]["2"]["rows"]
        self.assertEqual([(r["first"], r["last"]) for r in rows[:3]], [(0, 2), (2, 4), (4, 6)])
        self.assertIsNotNone(rows[0]["tangent"])
        self.assertIsNone(rows[1]["tangent"])
        self.assertIsNone(rows[2]["tangent"])

    def test_zero_noise_does_not_invent_covariance(self):
        keys, refs = self.fixture()
        for row in keys:
            row["camera_to_anchor"] = self.np.eye(4)
        result = diagnose(keys, refs.get)
        self.assertEqual(result["local"]["local_rotation_rad_per_sqrt_s"], 0)
        self.assertIsNone(result["blocks"]["20"]["rows"][0]["normalized_energy"])
