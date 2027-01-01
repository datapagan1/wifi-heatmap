import unittest
from importlib.util import find_spec

from tools.evaluation.tumvi_gap_diagnostic import (
    endpoint,
    horizontal_basis,
    roster,
    timed_intervals,
)


@unittest.skipUnless(find_spec("numpy"), "Need NumPy")
class TumviGapDiagnosticTest(unittest.TestCase):
    def test_timing_roster_no_extrapolation(self):
        import numpy as np

        origin = 1_000_000_000_000
        refs = np.arange(origin, origin + 140_000_000_000, 10_000_000, dtype=np.int64)
        rows = roster(origin, refs)
        self.assertEqual(len(rows), 40)
        self.assertEqual(rows[0]["start_s"], 25)
        self.assertEqual(
            int(refs[rows[0]["end_index"]] - refs[rows[0]["start_index"]]), 500_000_000
        )
        self.assertIsNone(endpoint(refs, int(refs[-1]) + 1))
        self.assertIsNone(endpoint(refs[::3], origin + 1))

    def test_native_coverage_refuses_likely_missing_sample(self):
        import numpy as np

        times = np.arange(1_000_000_000, 1_050_000_001, 5_000_000, dtype=np.int64)
        values = np.zeros((len(times), 6))
        rows = timed_intervals(times, values, 1_001_000_000, 1_049_000_000)
        self.assertEqual(rows[0][0], 1_001_000_000)
        self.assertEqual(rows[-1][1], 1_049_000_000)
        self.assertEqual(sum(b - a for a, b, _, _ in rows), 48_000_000)
        with self.assertRaises(ValueError):
            timed_intervals(
                np.delete(times, 3), np.delete(values, 3, axis=0), 1_001_000_000, 1_049_000_000
            )

    def test_horizontal_alias_basis_is_gravity_relative(self):
        import numpy as np

        for gravity in ([0, 0, -9.81], [0, -9.81, 0], [1, 2, -9]):
            first, second, up = horizontal_basis(gravity)
            basis = np.stack((first, second, up))
            np.testing.assert_allclose(basis @ basis.T, np.eye(3), atol=1e-12)
            np.testing.assert_allclose(up, -np.asarray(gravity) / np.linalg.norm(gravity))
