"""The app's C++ TSDF against the Python reference, on the host."""

import ctypes
import math
import random
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from tools.reconstruction.tsdf import TSDF

JNI = Path(__file__).parents[2] / "app/src/main/jni"
K = dict(fx=30.0, fy=30.0, cx=19.5, cy=14.5)
WIDTH, HEIGHT = 40, 30
# Around the camera, so that no picture is cut short.
FAR = 100.0


def floats(values):
    values = list(values)
    return (ctypes.c_float * len(values))(*values)


def camera(x, y, z, yaw):
    """Anchor to camera: looks along -z of the anchor at yaw 0, with y down in the picture."""
    c, s = math.cos(yaw), math.sin(yaw)
    rows = ((c, 0.0, -s), (0.0, -1.0, 0.0), (-s, 0.0, -c))
    return [[*r, -(r[0] * x + r[1] * y + r[2] * z)] for r in rows] + [[0, 0, 0, 1]]


@unittest.skipUnless(shutil.which("g++"), "needs g++")
class NativeTsdfTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.directory.cleanup)
        library = Path(cls.directory.name) / "tsdf.so"
        subprocess.run(
            ["g++", "-O2", "-std=c++17", "-Wall", "-Wextra", "-Werror", "-shared", "-fPIC"]
            + ["-fsanitize=undefined,float-cast-overflow", "-fsanitize-undefined-trap-on-error"]
            + [JNI / "tsdf.cpp", JNI / "evidence.cpp", "-o", library],
            check=True,
        )
        cls.native = native = ctypes.CDLL(str(library))
        f = ctypes.c_float
        native.tsdf_create.argtypes = [ctypes.c_void_p] * 2 + [f, f, ctypes.c_double]
        native.tsdf_create.restype = ctypes.c_void_p
        native.tsdf_integrate.argtypes = (
            [ctypes.c_void_p] * 3 + [ctypes.c_int] * 2 + [ctypes.c_void_p] * 2 + [f]
        )
        native.tsdf_enough.argtypes, native.tsdf_enough.restype = [ctypes.c_void_p], f
        native.tsdf_surface.argtypes = [ctypes.c_void_p, f, ctypes.c_void_p, ctypes.c_int]
        native.tsdf_walls.argtypes = [ctypes.c_void_p, f, f, ctypes.c_void_p, ctypes.c_int] + [
            ctypes.c_void_p,
            ctypes.c_int,
        ]
        native.tsdf_release.argtypes = [ctypes.c_void_p]

    def grid(self, lo, hi, voxel, truncation, budget=1e7):
        grid = self.native.tsdf_create(floats(lo), floats(hi), voxel, truncation, budget)
        if grid:
            self.addCleanup(self.native.tsdf_release, grid)
        return grid

    def integrate(self, grid, depth, confidence, matrix, reach=FAR):
        self.native.tsdf_integrate(
            grid,
            (ctypes.c_uint16 * len(depth))(*depth),
            None if confidence is None else bytes(confidence),
            WIDTH,
            HEIGHT,
            floats(K[k] for k in ("fx", "fy", "cx", "cy")),
            floats(v for row in matrix[:3] for v in row),
            reach,
        )

    def numbers(self, call):
        out = (ctypes.c_float * 300_000)()
        size = call(out, len(out))
        self.assertLessEqual(size, len(out))
        return [float(v) for v in out[:size]]

    def test_same_surface_as_the_reference(self):
        rng = random.Random(410)
        lo, hi = (-1.0, -0.5, -2.5), (1.0, 1.5, 0.5)
        for weighted in (True, False):
            with self.subTest(weighted=weighted):
                native, reference = self.grid(lo, hi, 0.1, 0.25), TSDF(lo, hi, 0.1, 0.25)
                for _ in range(4):
                    depth = [
                        rng.choice((0, 1)) * int(1500 + 9 * (i % WIDTH) + rng.uniform(-60, 60))
                        for i in range(WIDTH * HEIGHT)
                    ]
                    sure = [rng.randrange(256) for _ in depth] if weighted else None
                    matrix = camera(
                        rng.uniform(-0.3, 0.3), 0.5, rng.uniform(-0.2, 0.2), rng.uniform(-0.3, 0.3)
                    )
                    self.integrate(native, depth, sure, matrix)
                    reference.integrate(depth, WIDTH, HEIGHT, K, matrix, sure)
                flat = self.numbers(lambda out, n: self.native.tsdf_surface(native, 0.7, out, n))
                points, expected = list(zip(*[iter(flat)] * 3)), list(reference.surface_points(0.7))
                self.assertGreater(len(expected), 200)
                self.assertEqual(len(points), len(expected))
                for a, b in zip(points, expected):
                    self.assertLess(math.dist(a, b), 1e-4)

    def test_wall_in_front_of_the_camera_and_nothing_beyond_reach(self):
        route = []
        near, far = (self.grid((-4, -0.1, -4), (4, 2.4, 4), 0.05, 0.3) for _ in range(2))
        for i in range(9):
            x = -1 + 0.25 * i
            route += [0, x, 0]
            for grid, reach in ((near, 5), (far, 1.5)):
                self.integrate(grid, [2000] * (WIDTH * HEIGHT), None, camera(x, 1.2, 0, 0), reach)
        found, none = (
            self.numbers(
                lambda out, n, grid=grid: self.native.tsdf_walls(
                    grid, 0.7, 0, floats(route), len(route), out, n
                )
            )
            for grid in (near, far)
        )
        self.assertEqual(none, [])
        self.assertEqual(len(found), 4)
        ax, az, bx, bz = found
        # The surface is exact; the wall fitter rounds to its 5 cm cells.
        self.assertAlmostEqual(az, -2, delta=0.15)
        self.assertAlmostEqual(bz, -2, delta=0.15)
        self.assertGreater(abs(ax - bx), 3)

    def test_more_pictures_need_more_support(self):
        grid = self.grid((-1, 0, -3), (1, 2, 0), 0.1, 0.3)
        self.assertAlmostEqual(self.native.tsdf_enough(grid), 0.7, 5)
        for expected in (1, 2, 3):
            self.integrate(grid, [2000] * (WIDTH * HEIGHT), None, camera(0, 1.2, 0, 0))
            self.assertAlmostEqual(self.native.tsdf_enough(grid), expected, delta=0.11)
        # One wrong picture no longer adds a surface.
        before = self.numbers(lambda out, n: self.native.tsdf_surface(grid, 2.9, out, n))
        self.integrate(grid, [1000] * (WIDTH * HEIGHT), None, camera(0, 1.2, 0, 0))
        least = self.native.tsdf_enough(grid)
        after = self.numbers(lambda out, n: self.native.tsdf_surface(grid, least, out, n))
        self.assertGreater(len(before), 300)
        self.assertLess(max(after[2::3]), -1.8)

    def test_very_many_pictures_stay_within_the_histogram(self):
        grid = self.grid((-0.3, 0.9, -2.3), (0.3, 1.5, -1.7), 0.1, 0.3)
        for _ in range(1100):
            self.integrate(grid, [2000] * (WIDTH * HEIGHT), None, camera(0, 1.2, 0, 0))
        self.assertAlmostEqual(self.native.tsdf_enough(grid), 999.9, delta=0.1)

    def test_refuses_a_surface_with_too_many_points(self):
        grid = self.grid((-1, 0, -3), (1, 2, 0), 0.1, 0.3)
        self.integrate(grid, [2000] * (WIDTH * HEIGHT), None, camera(0, 1.2, 0, 0))
        size = len(self.numbers(lambda out, n: self.native.tsdf_surface(grid, 0.7, out, n)))
        self.assertGreater(size, 300)
        out = floats([0] * size)
        self.assertEqual(self.native.tsdf_surface(grid, 0.7, out, size - 3), -1)
        self.assertEqual(self.native.tsdf_surface(grid, 0.7, out, size), size)

    def test_refuses_an_area_over_budget(self):
        self.assertIsNone(self.grid((0, 0, 0), (1, 1, 1), 0.1, 0.25, budget=999))
        self.assertIsNotNone(self.grid((0, 0, 0), (1, 1, 1), 0.1, 0.25, budget=1000))
        self.assertIsNone(self.grid((0, 0, 0), (1e30, 1, 1), 0.1, 0.25))
        self.assertIsNone(self.grid((0, 0, 0), (0, 1, 1), 0.1, 0.25))
        # Cells this far away do not fit in an int.
        self.assertIsNone(self.grid((1.2e8, 0, 0), (1.2e8 + 16, 1, 1), 0.1, 0.25))


if __name__ == "__main__":
    unittest.main()
