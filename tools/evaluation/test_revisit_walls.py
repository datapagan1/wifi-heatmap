import importlib.util
import unittest

from tools.evaluation.revisit_walls import compare
from tools.reconstruction import test_observed_walls as room

WALLS = [((0, 0), (0, 3)), ((4, 0), (4, 3)), ((0, 0), (4, 0)), ((0, 3), (4, 3))]


# Every second pixel is used, so the pictures here are twice as large as in the room test.
CAMERA = {key: 2 * value for key, value in room.CAMERA.items()}


@unittest.skipUnless(importlib.util.find_spec("numpy"), "optional NumPy")
class RevisitWallsTest(unittest.TestCase):
    def setUp(self):
        import numpy as np

        self.np = np
        frames = list(room.ObservedWallsTest().frames())
        self.pictures = [(np.repeat(np.repeat(d, 2, 0), 2, 1), CAMERA) for d, *_ in frames]
        self.world = [pose for *_, pose in frames]
        self.true = self.moved(0)

    def moved(self, x):
        """The first camera stays, all later ones are x metres off in the plan."""
        shift = self.np.eye(4)
        shift[0, 3] = x
        back = self.np.linalg.inv(self.world[0])
        return [self.np.eye(4)] + [back @ shift @ pose for pose in self.world[1:]]

    def compare(self, before, after, doors=()):
        return compare(WALLS, doors, self.pictures, before, after, self.world[0])

    def test_gain_and_loss_have_the_right_sign(self):
        gain = self.compare(self.moved(0.4), self.true)
        self.assertGreater(gain["after"]["recall"], 0.95)
        self.assertLess(gain["harm"]["recall"], -0.3)
        self.assertTrue(gain["harm_passed"])
        self.assertFalse(self.compare(self.true, self.moved(0.4))["harm_passed"])

    def test_a_wall_moved_into_a_doorway_fails(self):
        door = ((0.4, 1.0), (0.4, 2.0))
        result = self.compare(self.true, self.moved(0.4), [door])
        self.assertEqual(result["newly_closed_doors"], [door])
        self.assertEqual(self.compare(self.moved(0.4), self.true, [door])["newly_closed_doors"], [])

    def test_a_picture_may_be_missing_only_with_its_pose(self):
        path = [self.true[0], None, *self.true[2:]]
        self.pictures[1] = None
        self.assertEqual(self.compare(path, path)["used"], len(self.pictures) - 1)
        for before, after in ((path, self.true), (self.true, self.true)):
            with self.assertRaisesRegex(ValueError, "coverage|picture"):
                self.compare(before, after)

    def test_a_moved_or_missing_start_is_refused(self):
        shifted = [self.moved(0.4)[1], *self.true[1:]]
        lost = [None] * len(self.true)
        for before, after in ((shifted, self.true), (self.true, shifted), (lost, lost)):
            with self.assertRaisesRegex(ValueError, "anchor|coverage"):
                self.compare(before, after)
        self.pictures = []
        with self.assertRaisesRegex(ValueError, "anchor"):
            self.compare([], [])

    def test_a_runaway_path_finds_nothing_but_broken_depth_is_no_result(self):
        far = [*self.true[:-1], self.moved(1e9)[-1]]
        result = self.compare(self.true, far)
        self.assertIn("too far", result["after"]["refusal"])
        self.assertEqual(result["after"]["recall"], 0)
        self.assertFalse(result["harm_passed"])
        self.pictures[0][0][0, 0] = float("nan")
        with self.assertRaisesRegex(ValueError, "finite"):
            self.compare(self.true, self.true)


if __name__ == "__main__":
    unittest.main()
