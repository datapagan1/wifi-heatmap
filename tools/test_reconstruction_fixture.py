import json
from pathlib import Path
import struct
import tempfile
import unittest

from reconstruction_fixture import dot, pose, render, scene, trace, write_fixture


class FixtureTest(unittest.TestCase):
    def test_explicit_door_and_lintel(self):
        surfaces = scene(False)
        door = trace(surfaces, (-2, 1.5, 0), (1, 0, 0))
        wall = trace(surfaces, (-2, 1.5, 1), (1, 0, 0))
        lintel = trace(surfaces, (-2, 2.3, 0), (1, 0, 0))
        self.assertEqual((door[0], door[-1].label), (5, 2))
        self.assertEqual((wall[0], wall[-1].label), (2, 6))
        self.assertEqual((lintel[0], lintel[-1].label), (2, 10))

    def test_calibration_and_normal(self):
        # Odd resolution gives a center pixel exactly on the principal ray.
        f = render((-2, 1.5, 0), 90, 9, 9, False, False, 0)
        i = 4 * 9 + 4
        self.assertEqual(f["depth"][i], 5000)
        self.assertEqual(f["labels"][i], 2)
        for actual, expected in zip(f["normals"][i * 3:i * 3 + 3], (0, 0, -1)):
            self.assertAlmostEqual(actual, expected)
        _, c2w, w2c = pose((-2, 1.5, 0), 90)
        world = [dot(row, (0, 0, 5, 1)) for row in c2w]
        for actual, expected in zip(world, (3, 1.5, 0, 1)):
            self.assertAlmostEqual(actual, expected)
        camera = [dot(row, world) for row in w2c]
        for actual, expected in zip(camera, (0, 0, 5, 1)):
            self.assertAlmostEqual(actual, expected)

    def test_texture_does_not_change_truth_geometry(self):
        blank = render((-2, 1.5, 0), 0, 32, 24, True, False, 42)
        textured = render((-2, 1.5, 0), 0, 32, 24, True, True, 42)
        for key in ("depth", "normals", "labels", "camera_to_anchor"):
            self.assertEqual(blank[key], textured[key])
        self.assertNotEqual(blank["rgb"], textured["rgb"])
        self.assertGreater(sum(bool(v) for v in textured["sparse"]),
                           sum(bool(v) for v in blank["sparse"]))
        for z, confidence in zip(blank["sparse"], blank["confidence"]):
            self.assertEqual(bool(z), bool(confidence))

    def test_export_is_deterministic_and_does_not_overwrite(self):
        with tempfile.TemporaryDirectory() as temp:
            a, b = Path(temp) / "a", Path(temp) / "b"
            m = write_fixture(a, 8, 8)
            write_fixture(b, 8, 8)
            self.assertEqual(len(m["frames"]), 24)
            self.assertEqual(json.loads(json.dumps(m)), json.loads((a / "fixture.json").read_text()))
            self.assertEqual(sorted(x.name for x in a.iterdir()), sorted(x.name for x in b.iterdir()))
            for path in a.iterdir():
                self.assertEqual(path.read_bytes(), (b / path.name).read_bytes())
            frame = m["frames"][0]["files"]
            self.assertEqual(len((a / frame["depth"]).read_bytes()), 128)
            self.assertEqual(len(struct.unpack("<192f", (a / frame["normals"]).read_bytes())), 192)
            with self.assertRaises(FileExistsError):
                write_fixture(a, 8, 8)


if __name__ == "__main__":
    unittest.main()
