import importlib.util
import unittest

from tools.evaluation import edge_scale_stress as stress


@unittest.skipUnless(importlib.util.find_spec("numpy"), "Need NumPy")
class EdgeScaleStressTest(unittest.TestCase):
    def test_global_and_block_bias_preserve_missing_and_input(self):
        import numpy as np

        depth = np.array([[0, 1, 2], [3, 0, 4]], dtype=float)
        before = depth.copy()
        for case, factor in stress.GLOBAL.items():
            np.testing.assert_array_equal(
                stress.perturb(depth, case, home=1, frame=0), depth * factor
            )
        for frame, factor in ((0, 1.05), (3, 1.05), (4, 0.95), (7, 0.95), (8, 1.05)):
            np.testing.assert_array_equal(
                stress.perturb(depth, "blocks5", home=1, frame=frame), depth * factor
            )
        np.testing.assert_array_equal(depth, before)

    def test_thinning_nested_deterministic_exact_and_not_filled(self):
        import numpy as np

        depth = np.arange(100, dtype=float).reshape(10, 10)
        a = stress.perturb(depth, "thin25", home=56000, frame=4)
        b = stress.perturb(depth, "thin5", home=56000, frame=4)
        self.assertEqual(np.count_nonzero(a), 24)
        self.assertEqual(np.count_nonzero(b), 4)
        self.assertTrue(((b == 0) | (b == a)).all())
        np.testing.assert_array_equal(a, stress.perturb(depth, "thin25", home=56000, frame=4))
        self.assertTrue(((a == 0) | (a == depth)).all())

    def test_coherent_columns_and_negative_range_refused(self):
        import numpy as np

        depth = np.array([[0.2, 1, 1], [1, 0, 1]], dtype=float)
        near = stress.perturb(depth, "left60_near", home=56000, frame=0)
        far = stress.perturb(depth, "left60_far", home=56000, frame=0)
        np.testing.assert_allclose(near, [[0, 0.7, 1], [0.7, 0, 1]])
        np.testing.assert_allclose(far, [[0.5, 1.3, 1], [1.3, 0, 1]])

    def test_reject_invalid_measurement_or_case(self):
        for depth in ([[-1.0]], [[float("nan")]], [1.0]):
            with self.assertRaises(ValueError):
                stress.perturb(depth, "unchanged", home=1, frame=1)
        with self.assertRaises(ValueError):
            stress.perturb([[1.0]], "other", home=1, frame=1)

    def test_exact_replay_and_all_cases_on_small_fixture(self):
        import json
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from unittest.mock import patch

        import numpy as np

        from tools.evaluation import edge_scale

        home, paint = 56000, "plain"
        camera = dict(fx=50.0, fy=50.0, cx=9.5, cy=9.5)
        points = np.full((1, 20, 20), 1.00049)
        learned = np.full_like(points, 2.0, dtype=np.float32)
        with TemporaryDirectory() as folder:
            path = Path(folder) / "fixture.npz"
            reference = Path(folder) / "fixture.json"
            np.savez(
                path,
                learned=learned,
                poses=np.eye(4)[None],
                cameras=np.array([[camera[k] for k in edge_scale.CAMERA]]),
                source=np.array([camera[k] for k in edge_scale.CAMERA]),
                measured_upright_m=points,
                measured_off_wall_middle_m=points,
            )
            record = dict(
                seed=home,
                paint=paint,
                file_sha256=stress.digest(path.read_bytes()),
                **edge_scale.replay(home, path),
            )
            reference.write_text(json.dumps(record))
            fake_pins = {home: ("unused", stress.digest(learned.tobytes()), "unused")}
            with (
                patch.object(stress, "LEARNED", fake_pins),
                patch.object(stress, "UPRIGHT", {home: stress.digest(points.tobytes())}),
            ):
                report = stress.evaluate(home, paint, path, reference)
                self.assertEqual(tuple(report["cases"]), stress.CASES)
                self.assertAlmostEqual(
                    report["cases"]["unchanged"]["frames"][0]["factor"], 0.500245
                )
                self.assertEqual(report["cases"]["thin25"]["refused"], 1)
                self.assertEqual(report["cases"]["thin5"]["candidate"]["score"]["pictures"], 0)
                self.assertTrue(report["cases"]["thin5"]["candidate"]["empty"])
                record["arrays"]["source"]["sha256"] = "wrong"
                reference.write_text(json.dumps(record))
                with self.assertRaisesRegex(ValueError, "metadata differs"):
                    stress.evaluate(home, paint, path, reference)
