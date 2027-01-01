import unittest

from tools.evaluation import fixture
from tools.evaluation import revisit_native_render as render
from tools.reconstruction import rgbd_chain


class NativeRendererTest(unittest.TestCase):
    def test_schedule_preserves_original_keys(self):
        keys = fixture.frame_poses(fixture.layout_definition(render.LAYOUT), "walking-revisit")
        rows = list(render.schedule())
        self.assertEqual(len(rows), 1561)
        self.assertEqual([row[1:] for row in rows[::30]], keys)
        times = rgbd_chain.timestamps(row[0] for row in rows)
        self.assertEqual(
            [r["rgb_ns"] for r in rgbd_chain.pairs(times, times, keyframes=True)], list(times[::30])
        )
        self.assertLessEqual(max(b - a for a, b in zip(times, times[1:])), 33_333_334)

    def test_vector_rgb_depth_exact_original(self):
        try:
            import numpy as np
        except ImportError:
            self.skipTest("NumPy required")
        # Seeds 11000 and 12000 are development homes; the twins share one material pattern.
        for layout, camera in (("random-11000", "walking-revisit"), ("twins-12000", "walking")):
            definition = fixture.layout_definition(layout)
            keys = fixture.frame_poses(definition, camera)
            for p, yaw, pitch in (keys[i] for i in (0, 10, 20, 40, -1)):
                rgb, depth = render.render_rgbd(p, yaw, pitch, 80, 60, layout)
                scalar = fixture.render(
                    p,
                    yaw,
                    80,
                    60,
                    True,
                    True,
                    1,
                    pitch=pitch,
                    layout=layout,
                    texture="material",
                )
                self.assertEqual(rgb.tobytes(), scalar["rgb"])
                np.testing.assert_array_equal(depth.ravel(), scalar["depth"])
