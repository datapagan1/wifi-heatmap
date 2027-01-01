import unittest
from importlib.util import find_spec

from tools.evaluation import fixture
from tools.evaluation import wall_depth_dropout as dropout


@unittest.skipUnless(find_spec("numpy"), "Need NumPy")
class WallDepthDropoutTest(unittest.TestCase):
    def test_paired_subset_and_exact_count(self):
        import numpy as np

        depth = np.full((40, 50), 2000, dtype=np.uint16)
        depth[:2] = 0
        blocked = np.zeros_like(depth, dtype=bool)
        blocked[:, :20] = True
        masks = dict.fromkeys(dropout.DROPOUTS, blocked)
        values, counts = dropout.sampled_depth(depth, masks, [56000, 1])
        self.assertEqual(counts["blank_two"], counts["matched_blank_two"])
        self.assertLess(counts["blank_two"], counts["baseline"])
        self.assertTrue(np.all(values["blank_two"][blocked] == 0))
        for name in dropout.CONDITIONS[1:]:
            kept = values[name] > 0
            np.testing.assert_array_equal(values[name][kept], values["baseline"][kept])
        repeated, _ = dropout.sampled_depth(depth, masks, [56000, 1])
        for name in values:
            np.testing.assert_array_equal(values[name], repeated[name])

    def test_blocked_face_uses_world_pose_and_preserves_no_hit(self):
        import numpy as np

        camera = dict(fx=1, fy=1, cx=0, cy=0)
        pose = np.eye(4)
        pose[2, 3] = 2
        surface = fixture.Surface(2, 3, (0, 0, 3), (2, 2, 3), (100, 100, 100), 7)
        depth = np.array([[1.0, 0.0], [1.0, 1.5]])
        actual = dropout.blocked_masks(depth, camera, pose, [surface], {7})
        np.testing.assert_array_equal(actual["blank_two"], [[True, False], [True, False]])
        self.assertFalse(actual["edge_two"].any())
        self.assertFalse(
            dropout.blocked_masks(depth, camera, pose, [surface], {8})["blank_two"].any()
        )

    def test_edge_bands_and_all_wall_vs_selected(self):
        import numpy as np

        camera = dict(fx=10, fy=10, cx=0, cy=0)
        pose = np.eye(4)
        depth = np.ones((11, 11))
        wall = fixture.Surface(2, 1, (0, 0, 1), (1, 1, 1), (100, 100, 100), 7)
        masks = dropout.blocked_masks(depth, camera, pose, [wall], {7})
        self.assertTrue(masks["blank_two"].all())
        self.assertTrue(masks["edge_two"][5, 5])
        self.assertFalse(masks["edge_two"][1, 5])
        self.assertFalse(masks["edge_two"][5, 9])
        np.testing.assert_array_equal(masks["edge_two"], masks["edge_all"])
        masks = dropout.blocked_masks(depth, camera, pose, [wall], {8})
        self.assertFalse(masks["edge_two"].any())
        self.assertTrue(masks["edge_all"][5, 5])

    def test_geometry_only_choice_and_heldout_refusal(self):
        definition = dict(
            walls_xz_m=[((0, 0), (3, 0)), ((0, 0), (0, 3)), ((0, 1), (2, 1))], outer_count=2
        )
        self.assertEqual(dropout.selected_walls(definition), [0, 2])
        with self.assertRaises(ValueError):
            dropout.measure(21000)
