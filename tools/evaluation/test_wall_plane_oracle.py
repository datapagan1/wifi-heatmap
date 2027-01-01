import unittest
from importlib.util import find_spec

from tools.evaluation import fixture
from tools.evaluation import wall_plane_oracle as oracle


@unittest.skipUnless(find_spec("numpy"), "Need NumPy")
class WallPlaneOracleTest(unittest.TestCase):
    def test_equal_view_fit_and_empty(self):
        import numpy as np

        total = oracle.accumulator(((0, 0), (2, 0)), 2.5)
        self.assertEqual(oracle.summarize(total)["status"], "insufficient_views")
        oracle.add_view(total, np.array([[0, 0.5, 0.1], [2, 1.5, 0.1]]))
        oracle.add_view(total, np.tile([[0, 0.5, -0.1], [2, 1.5, -0.1]], (10, 1)))
        row = oracle.summarize(total)
        self.assertEqual(row["views"], 2)
        self.assertEqual(row["points"], 22)
        self.assertAlmostEqual(row["angular_error_deg"], 0)
        self.assertAlmostEqual(row["midpoint_offset_m"], 0)
        self.assertLess(row["surface_bins_fraction"], 0.1)

    def test_ambiguous_intersection_refused(self):
        import numpy as np

        camera = dict(fx=1, fy=1, cx=0, cy=0)
        surface = fixture.Surface(2, 1, (0, 0, 1), (2, 2, 1), (0, 0, 0), 1)
        floor = fixture.Surface(1, 0, (0, 0, 0), (2, 0, 2), (0, 0, 0), 2, "floor")
        depth = np.array([[1.0, 0.0], [1.0, 1.0]])
        actual = oracle.unique_surfaces(depth, camera, np.eye(4), [surface, floor])
        np.testing.assert_array_equal(actual, [[-2, -1], [0, 0]])

    def test_each_scored_face_has_one_physical_surface(self):
        for seed in oracle.EXPECTED:
            layout = f"random-{seed}"
            d = fixture.layout_definition(layout)
            faces = oracle.wall_faces.wall_faces(
                d["walls_xz_m"], d["outer_count"], fixture.thickness_for(layout, None)
            )
            mapping = oracle.face_surface_ids(d, fixture.scene(True, layout=layout), faces)
            self.assertEqual(len(mapping), sum(map(len, faces)))

    def test_upright_filter_uses_measured_height_for_both_conditions(self):
        import numpy as np

        points = np.array([[0, 0.19, 0], [1, 0.20, 0], [2, 1.0, 0], [3, 2.30, 0], [4, 2.31, 0]])
        np.testing.assert_array_equal(oracle.upright_points(points, 2.5), points[1:4])
        self.assertEqual(len(oracle.upright_points(points[:1], 2.5)), 0)
