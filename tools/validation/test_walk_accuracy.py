import tempfile
import unittest
from pathlib import Path

from .walk_accuracy import Stop, evaluate, load_samples, load_stops


class WalkAccuracyTest(unittest.TestCase):
    def setUp(self):
        # A, B, held-out C, return to A, with distinct timestamp windows.
        self.stops = [
            Stop(p, i * 100, i * 100 + 50) for i, p in enumerate([0j, 2 + 0j, 2 + 2j, 0j])
        ]

    def samples(self, points):
        return [
            (i * 100 + t, p) for i, p in enumerate(points) if p is not None for t in (10, 20, 30)
        ]

    def test_standalone_rotation_translation_and_drift(self):
        points = [3 + 4j, 3 + 6j, 1 + 6j, 3 + 4.4j]
        report = evaluate(self.samples(points), self.stops)
        self.assertTrue(report["complete"])
        self.assertEqual(2, report["evaluated_stops"])
        self.assertAlmostEqual(0.2, report["median_error_m"])
        self.assertAlmostEqual(0.4, report["worst_error_m"])
        self.assertAlmostEqual(0.4, report["loop_drift_m"])

    def test_right_turn_uses_positive_y_not_a_mirrored_frame(self):
        # A -> B is +X; the next stop to the right is +Y.
        references = [0j, 3 + 0j, 3 + 2j, 0j]
        stops = [Stop(p, i * 100, i * 100 + 50) for i, p in enumerate(references)]
        observed = [4 + 5j, 4 + 8j, 2 + 8j, 4 + 5j]
        report = evaluate(self.samples(observed), stops)
        self.assertAlmostEqual(0, report["worst_error_m"])
        # A mirrored route has identical anchors and loop closure but is not a rotation.
        mirrored = [4 + 5j, 4 + 8j, 6 + 8j, 4 + 5j]
        report = evaluate(self.samples(mirrored), stops)
        self.assertAlmostEqual(0, report["anchor_distance_error_m"])
        self.assertAlmostEqual(4, report["worst_error_m"])

    def test_no_scale_fit_can_hide_metric_error(self):
        points = [0j, 1 + 0j, 1 + 1j, 0j]
        report = evaluate(self.samples(points), self.stops)
        self.assertAlmostEqual(1, report["anchor_distance_error_m"])
        self.assertAlmostEqual(2**0.5, report["worst_error_m"])

    def test_imported_does_not_fit_transform(self):
        points = [1j, 2 + 1j, 2 + 3j, 1j]
        report = evaluate(self.samples(points), self.stops, imported=True)
        self.assertEqual(4, report["evaluated_stops"])
        self.assertAlmostEqual(1, report["median_error_m"])
        self.assertAlmostEqual(0, report["loop_drift_m"])

    def test_missing_stops_do_not_become_zero_error(self):
        report = evaluate(self.samples([0j, 2 + 0j, None, 0j]), self.stops)
        self.assertFalse(report["complete"])
        self.assertEqual([3], report["insufficient_stops"])
        self.assertEqual(1, report["evaluated_stops"])
        report = evaluate(self.samples([0j, None, 2 + 2j, 0j]), self.stops)
        self.assertIsNone(report["median_error_m"])
        self.assertFalse(report["complete"])

    def test_bad_windows_and_nonreturn_route_are_rejected(self):
        with self.assertRaises(ValueError):
            evaluate([], [*self.stops[:-1], Stop(1j, 300, 350)])
        with self.assertRaises(ValueError):
            evaluate([], [self.stops[0], Stop(2 + 0j, 40, 150), *self.stops[2:]])

    def test_csv_ignores_manual_samples_and_private_columns(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "survey.csv"
            path.write_text(
                "time_ms,x_m,y_m,automatic,bssid\n10,0,1,true,private\n20,5,6,false,private\n"
            )
            self.assertEqual([(10, 1j)], load_samples(path))
            path.write_text("x_m,y_m,start_ms,end_ms\n0,1,10,20\n")
            self.assertEqual([Stop(1j, 10, 20)], load_stops(path))
            path.write_text("time_ms,x_m,y_m,automatic\n10,nan,1,true\n")
            with self.assertRaises(ValueError):
                load_samples(path)


if __name__ == "__main__":
    unittest.main()
