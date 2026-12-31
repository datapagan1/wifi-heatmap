import unittest
from unittest import mock

from tools.reconstruction import revisit

SECOND = 1_000_000_000


class RevisitTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import cv2
            import numpy as np
        except ImportError:
            raise unittest.SkipTest("OpenCV or NumPy unavailable") from None
        cls.cv, cls.np = cv2, np

    def at(self, x):
        pose = self.np.eye(4)
        pose[0, 3] = x
        return pose

    def walk(self, end, seen, poses=None):
        """26 pictures: 3 m out and back, the chain ends at `end`, matches claim `seen`."""
        xs = [0.25 * min(i, 24 - i) for i in range(25)] + [0.0]
        poses = poses or [self.at(x + end * i / 25) for i, x in enumerate(xs)]
        info = dict(matches=60, inliers=50, weak_spread=0.1, reason=None)

        def match(i, j):
            # Pictures 0 and 1 are recognized in the last three.
            if i > 1 or j < 23:
                return None, dict(matches=0, inliers=0, reason="too_few_matches")
            return self.at(xs[j] + seen - xs[i]), info

        with mock.patch.object(revisit, "match", match):
            return revisit.recognize(list(range(26)), [i * SECOND for i in range(26)], poses)

    def test_return_is_one_piece_of_evidence(self):
        result = self.walk(end=0.2, seen=0.0)
        accepted = [r for r in result["pairs"] if r["reason"] is None]
        self.assertEqual(len(accepted), 6)
        self.assertEqual(result["groups"], 1)
        self.assertTrue(all(r["later"] - r["earlier"] >= 20 for r in result["pairs"]))

    def test_equal_room_is_refused_although_neighbours_agree(self):
        result = self.walk(end=0.0, seen=4.0)
        reasons = {r["reason"] for r in result["pairs"] if "jump_m" in r}
        self.assertEqual(reasons, {"conflict_with_walk"})
        self.assertEqual(result["groups"], 0)

    def test_picture_without_chain_pose_is_refused_not_guessed(self):
        poses = [self.at(0.0) for _ in range(26)]
        poses[25] = None
        rows = self.walk(end=0.0, seen=0.0, poses=poses)["pairs"]
        self.assertEqual({r["reason"] for r in rows if r["later"] == 25}, {"no_chain_pose"})

    def test_measured_pose_with_lens_distortion(self):
        cv, np = self.cv, self.np
        k = np.array([[517.3, 0, 318.6], [0, 516.5, 255.3], [0, 0, 1]])
        lens = np.array([0.2624, -0.9531, -0.0054, 0.0026, 1.1633])
        noise = np.random.default_rng(2).integers(0, 256, (120, 160), dtype=np.uint8)
        wall = cv.resize(noise, (1600, 1200), interpolation=cv.INTER_CUBIC)

        def picture(shift):
            # A wall 2 m away, 2.5 mm per texel, seen through the real lens.
            v, u = np.mgrid[:480, :640].astype(np.float32)
            rays = cv.undistortPoints(np.dstack((u, v)).reshape(-1, 1, 2), k, lens)
            texel = (rays.reshape(480, 640, 2) * 2 + [shift, 0]) / 0.0025 + [800, 600]
            gray = cv.remap(wall, texel.astype(np.float32), None, cv.INTER_LINEAR)
            return revisit.frame(gray, np.full((480, 640), 2.0), k, lens)

        pose, info = revisit.match(picture(0.0), picture(0.1))
        self.assertIsNone(info["reason"])
        np.testing.assert_allclose(pose, self.at(0.1), atol=0.005)


if __name__ == "__main__":
    unittest.main()
