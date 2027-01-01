import unittest
from importlib.util import find_spec
from unittest.mock import patch

from tools.evaluation import multi_return_oracle as oracle


@unittest.skipUnless(find_spec("numpy") and find_spec("scipy"), "Need NumPy and SciPy")
class MultiReturnOracleTest(unittest.TestCase):
    def test_exact_factors_and_fixed_nested_path(self):
        import numpy as np

        truth = []
        for i in range(10):
            pose = np.eye(4)
            pose[0, 3] = 3 + i
            truth.append(pose)
        designated = [dict(earlier_key=i, later_key=i + 5) for i in range(4)]
        pairs = oracle.exact_pairs(truth, designated)
        self.assertEqual([p["group"] for p in pairs], [0, 1, 2, 3])
        self.assertAlmostEqual(pairs[3]["later_in_earlier"][0][3], 5)
        with patch.object(
            oracle.revisit_graph, "solve_graph", return_value={"status": "fake"}
        ) as solve:
            result = oracle.predict(truth, designated, 55000, 1000)
        self.assertEqual([len(c.args[2]) for c in solve.call_args_list], [0, 1, 2, 4])
        self.assertTrue(all(c.args[0] is result["baseline"] for c in solve.call_args_list))
        self.assertEqual(solve.call_args_list[-1].args[2], pairs)
        self.assertEqual(result["runs"][0]["count"], 0)
        np.testing.assert_array_equal(oracle.relative_path(truth)[0], np.eye(4))
        np.testing.assert_allclose(oracle.relative_path(truth)[-1][0][3], 9)

    def test_score_keeps_no_drawn_wall_precision_unavailable(self):
        import numpy as np

        definition = oracle.fixture.layout_definition("random-55000")
        poses = [np.eye(4).tolist()]
        comparison = dict(
            before={"walls_xz_m": []},
            after={"walls_xz_m": [], "refusal": "out of range"},
            newly_closed_doors=[],
        )
        with patch.object(oracle.revisit_walls, "compare", return_value=comparison):
            score = oracle.quality(definition, np.eye(4), poses, [], poses, poses)
        self.assertIsNone(score["change_at_10cm"]["drawn_correct"])
        self.assertEqual(score["change_at_10cm"]["walls_found"], 0)
        self.assertEqual(score["geometry_refusal"], "out of range")
        self.assertTrue(score["unchanged"])
        self.assertEqual(score["path_rms_m"], 0)

    def test_unknown_drift_seed_refuses(self):
        with self.assertRaises(ValueError):
            oracle.predict([], [{}] * 4, 55000, 999)
