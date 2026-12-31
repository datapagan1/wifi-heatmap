import importlib.util
import unittest

from tools.reconstruction.observed_walls import _headings, _supported, _widened, observed_walls

CAMERA = dict(fx=60.0, fy=60.0, cx=47.5, cy=35.5)


@unittest.skipUnless(importlib.util.find_spec("numpy"), "optional NumPy")
class ObservedWallsTest(unittest.TestCase):
    """A 4 x 3 m room, 2.5 m high, rendered by ray casting from its middle."""

    def test_impossible_depth_is_refused_before_it_fills_the_memory(self):
        import numpy as np

        depth = np.full((72, 96), 100_000.0)
        aside = np.array([[0, 0, 1, 0], [0, -1, 0, 0], [1, 0, 0, 0], [0, 0, 0, 1.0]])
        frames = [(depth, CAMERA, np.diag([1.0, -1, -1, 1])), (depth, CAMERA, aside)]
        with self.assertRaisesRegex(ValueError, "probably wrong"):
            observed_walls(frames, 0)

    def test_one_far_away_camera_and_point_are_refused(self):
        import numpy as np

        for far in (1e9, 1e100):
            near, away = np.diag([1.0, -1, -1, 1]), np.diag([1.0, -1, -1, 1])
            away[0, 3] = far
            point = np.zeros((72, 96))
            point[0, 0] = far
            frames = [(np.full((72, 96), 2.0), CAMERA, near), (point, CAMERA, away)]
            with self.assertRaisesRegex(ValueError, "probably wrong"):
                observed_walls(frames, 0)

    def frames(self, boxes=(), turn=0.0, opening=None):
        import numpy as np

        v, u = np.mgrid[0:72, 0:96]
        ray = np.stack(
            [
                (u - CAMERA["cx"]) / CAMERA["fx"],
                (v - CAMERA["cy"]) / CAMERA["fy"],
                np.ones(u.shape),
            ],
            -1,
        )
        c, s = np.cos(turn), np.sin(turn)
        world = np.array([[c, 0, -s], [0, 1, 0], [s, 0, c]])
        for yaw in np.arange(0, 2 * np.pi, np.pi / 6):
            for eye in ((1.7, 1.4, 1.3), (2.3, 1.4, 1.7)):
                forward = np.array([np.sin(yaw), 0, np.cos(yaw)])
                right = np.array([-np.cos(yaw), 0, np.sin(yaw)])
                pose = np.eye(4)
                pose[:3, :3] = np.column_stack([right, [0, -1, 0], forward])
                direction = ray @ pose[:3, :3].T
                with np.errstate(divide="ignore", invalid="ignore"):
                    planes = np.stack(
                        [
                            ((0.0, 0.0, 0.0) - np.array(eye)) / direction,
                            ((4.0, 2.5, 3.0) - np.array(eye)) / direction,
                        ]
                    )
                    depth = np.nanmin(np.nanmax(planes, 0), -1)
                    if opening:
                        x = eye[0] + depth * direction[..., 0]
                        y = eye[1] + depth * direction[..., 1]
                        z = eye[2] + depth * direction[..., 2]
                        hole = (z > 2.99) & (x > opening[0]) & (x < opening[1]) & (y < 2.05)
                        depth = np.where(hole, depth + 2, depth)
                    for low, high in boxes:
                        near = (np.array(low) - eye) / direction
                        far = (np.array(high) - eye) / direction
                        enter = np.nanmax(np.minimum(near, far), -1)
                        leave = np.nanmin(np.maximum(near, far), -1)
                        depth = np.where(
                            (enter < leave) & (enter > 0) & (enter < depth), enter, depth
                        )
                pose[:3, :3] = world @ pose[:3, :3]
                pose[:3, 3] = world @ np.array(eye)
                yield depth, CAMERA, pose

    def covered(self, walls, a, b):
        """Share of the line from a to b with a wall within 10 cm."""
        import numpy as np

        points = np.linspace(a, b, 60)
        near = np.zeros(60, bool)
        for p, q in np.array(walls).reshape(-1, 2, 2):
            t = np.clip((points - p) @ (q - p) / ((q - p) @ (q - p)), 0, 1)
            near |= np.linalg.norm(points - p - t[:, None] * (q - p), axis=1) < 0.1
        return near.mean()

    def test_turned_room_has_four_walls_at_its_own_angle(self):
        import numpy as np

        for degrees in (0, 25, 44.8, 89.9):
            turn = np.radians(degrees)
            walls = observed_walls(self.frames(turn=turn), 0.0)
            c, s = np.cos(turn), np.sin(turn)
            corners = [(c * x - s * z, s * x + c * z) for x, z in ((0, 0), (4, 0), (4, 3), (0, 3))]
            for a, b in zip(corners, corners[1:] + corners[:1]):
                self.assertGreater(self.covered(walls, a, b), 0.9)
            self.assertLess(sum(np.hypot(a[0] - b[0], a[1] - b[1]) for a, b in walls), 15)
            for (ax, az), (bx, bz) in walls:
                error = (np.degrees(np.arctan2(bz - az, bx - ax)) - degrees + 45) % 90 - 45
                self.assertLess(abs(error), 0.2)

    def test_table_is_not_a_wall_but_a_full_height_partition_is(self):
        edge = ((2.6, 0.5), (3.4, 0.5))
        for top, expected in ((0.8, 0), (2.5, 1)):
            walls = observed_walls(self.frames([((2.6, 0, 0.3), (3.4, top, 0.5))]), 0.0)
            self.assertAlmostEqual(self.covered(walls, *edge), expected, delta=0.15)

    def test_doorway_stays_open(self):
        walls = observed_walls(self.frames(opening=(1.5, 2.4)), 0.0)
        self.assertEqual(self.covered(walls, (1.65, 3), (2.25, 3)), 0)
        self.assertGreater(self.covered(walls, (0.1, 3), (1.4, 3)), 0.9)

    def test_one_wrong_picture_is_outvoted(self):
        frames = list(self.frames())
        depth, camera, pose = frames[0]
        walls = observed_walls([(depth * 0.5, camera, pose)] + frames, 0.0)
        inside = [w for w in walls if all(0.3 < x < 3.7 and 0.3 < z < 2.7 for x, z in w)]
        self.assertEqual(inside, [])

    def test_one_picture_is_one_vote_however_thick_its_hits_are(self):
        import numpy as np

        hit = np.zeros((20, 10, 20), bool)
        hit[9:12, :, :12] = True
        passes = np.zeros(hit.shape, int)
        passes[10, :, :12] = passes[13:17, :, :12] = 2
        self.assertEqual(_widened(hit, 0).sum(), 5 * 10 * 12)
        self.assertFalse(
            _supported(hit.astype(int), _widened(hit, 0).astype(int), passes)[10].any()
        )

    def test_surface_without_a_direction_has_no_heading(self):
        import numpy as np

        self.assertEqual(len(_headings(np.zeros((8, 8, 3)), np.ones((8, 8), bool))), 0)

    def test_cameras_are_rotations(self):
        import numpy as np

        for _, _, pose in self.frames(turn=0.4):
            self.assertAlmostEqual(np.linalg.det(pose[:3, :3]), 1)

    def test_nothing_seen_gives_no_walls_and_bad_depth_is_refused(self):
        import numpy as np

        self.assertEqual(observed_walls([(np.zeros((72, 96)), CAMERA, np.eye(4))], 0.0), [])
        with self.assertRaises(ValueError):
            observed_walls([(np.full((72, 96), np.nan), CAMERA, np.eye(4))], 0.0)


if __name__ == "__main__":
    unittest.main()
