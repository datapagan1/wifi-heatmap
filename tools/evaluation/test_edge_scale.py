import unittest
from importlib.util import find_spec
from pathlib import Path
from tempfile import TemporaryDirectory

from tools.evaluation import edge_scale, fixture, revisit_native_render


@unittest.skipUnless(find_spec("numpy"), "Need NumPy")
class EdgeScaleTest(unittest.TestCase):
    camera = dict(fx=50, fy=50, cx=49.5, cy=49.5)

    def test_size_ignores_a_few_wrong_points_and_needs_enough(self):
        import numpy as np

        learned = np.full((50, 50), 2.0)
        small = dict(fx=25, fy=25, cx=24.5, cy=24.5)
        points = np.zeros((100, 100))
        points[:30, :10] = 2.5
        points[0, :10] = 9
        self.assertAlmostEqual(edge_scale.size_from(learned, small, points, self.camera), 1.25)
        points[20:] = 0
        self.assertIsNotNone(edge_scale.size_from(learned, small, points, self.camera))
        points[19] = 0
        self.assertIsNone(edge_scale.size_from(learned, small, points, self.camera))

    def test_impossible_depth_is_no_pair(self):
        import numpy as np

        points = np.zeros((100, 100))
        points[:30, :10] = 3.0
        good = np.full((100, 100), 2.0)
        for wrong in (-1.0, 0.0, np.nan, np.inf, -np.inf):
            bad = points.copy()
            bad[:15, :10] = wrong
            self.assertIsNone(edge_scale.size_from(good, self.camera, bad, self.camera))
            learned = good.copy()
            learned[:15, :10] = wrong
            self.assertIsNone(edge_scale.size_from(learned, self.camera, points, self.camera))
            learned[:10, :10] = 2.0
            self.assertEqual(edge_scale.size_from(learned, self.camera, points, self.camera), 1.5)

    def test_saved_arrays_give_the_same_sizes(self):
        import numpy as np

        seed, source = 56000, fixture.intrinsics(640, 480)
        layout = f"random-{seed}"
        key = fixture.frame_poses(fixture.layout_definition(layout), "walking")[0]
        pose = np.array(fixture.pose(*key)[1])
        ideal = revisit_native_render.render_rgbd(*key, layout=layout)[1] / 1000
        learned = np.float32(ideal[None] * 0.9)
        with TemporaryDirectory() as folder:
            path = Path(folder) / "arrays.npz"
            edge_scale.save(path, seed, learned, [source], [pose], [ideal])
            arrays, result = edge_scale.load(path), edge_scale.replay(seed, path)
        surfaces = fixture.scene(True, layout=layout)
        for edges in edge_scale.EDGES:
            points = edge_scale.measured(ideal, seed, 0) * edge_scale.near_edges(
                ideal, source, pose, surfaces, edges
            )
            np.testing.assert_array_equal(arrays[f"measured_{edges}_m"][0], points)
            self.assertEqual(
                result["scores"][edges]["factors"],
                [edge_scale.size_from(learned[0], source, points, source)],
            )

    def test_upright_edges_leave_out_floor_and_ceiling_lines(self):
        import numpy as np

        wall = fixture.Surface(2, 1, (-1, -1, 1), (1, 1, 1), (0, 0, 0), 1)
        depth = np.ones((100, 100))
        upright, all_edges = (
            edge_scale.near_edges(depth, self.camera, np.eye(4), [wall], e)
            for e in ("upright", "off_wall_middle")
        )
        self.assertTrue(upright[50, 2] and upright[50, 97] and all_edges[2, 50])
        self.assertFalse(upright[2, 50] or upright[50, 50] or all_edges[50, 50])
        self.assertTrue((all_edges | ~upright).all())

    def test_paint_changes_only_colours_and_is_undone(self):
        import numpy as np

        key = fixture.frame_poses(fixture.layout_definition("random-56000"), "walking")[0]

        def render():
            return revisit_native_render.render_rgbd(
                *key, width=64, height=48, layout="random-56000"
            )

        before = render()
        for paint in ("plain", "white"):
            with edge_scale.painted(paint):
                rgb, depth = render()
            np.testing.assert_array_equal(depth, before[1])
            self.assertFalse(np.array_equal(rgb, before[0]))
        np.testing.assert_array_equal(render()[0], before[0])

    def test_other_homes_are_refused(self):
        with self.assertRaises(ValueError):
            edge_scale.views(43000, "plain")
