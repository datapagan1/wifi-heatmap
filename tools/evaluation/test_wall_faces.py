import math
import unittest

from tools.evaluation.wall_faces import face_report, wall_faces

OUTER = ((0, 0), (4, 0))
INNER = ((0, 3), (4, 3))
FACES = wall_faces([OUTER, INNER], 1, 0.3)


def line(z):
    return ((0, z), (4, z))


class WallFacesTest(unittest.TestCase):
    def shares(self, *drawn):
        report = face_report(FACES, drawn)
        return [
            [round(v, 3) for v in report[key].values()]
            for key in ("drawn_correct", "walls_found", "faces_found")
        ]

    def test_partitions_have_two_faces_and_outer_walls_one(self):
        self.assertEqual([len(wall) for wall in FACES], [1, 2])
        self.assertEqual(sorted(round(f[0][1], 6) for f in FACES[1]), [2.85, 3.15])
        self.assertEqual([len(w) for w in wall_faces([OUTER, INNER], 1, 0)], [1, 1])

    def test_one_correct_face_finds_the_wall_but_not_its_other_side(self):
        correct, walls, faces = self.shares(line(0), line(2.85))
        self.assertEqual(correct, [1, 1, 1])
        self.assertEqual(walls, [1, 1, 1])
        self.assertEqual(faces, [0.667] * 3)
        self.assertEqual(self.shares(line(0), line(2.85), line(3.15))[2], [1, 1, 1])

    def test_the_middle_of_a_thick_wall_is_not_a_measured_face(self):
        correct, walls, _ = self.shares(line(0), line(3))
        self.assertEqual(correct, [0.5, 0.5, 1])
        self.assertEqual(walls, [0.5, 0.5, 1])

    def test_a_shifted_or_invented_wall_costs_what_it_should(self):
        self.assertEqual(self.shares(line(0.08))[0], [0, 1, 1])
        self.assertEqual(self.shares(line(0), line(1.5))[0], [0.5] * 3)
        self.assertEqual(self.shares(((1, 0), (1, 3)))[0], [0] * 3)
        # Half of one of two walls. The tolerance also reaches past the line's end.
        self.assertAlmostEqual(self.shares(((0, 0), (2, 0)))[1][0], 0.25, delta=0.01)

    def test_nothing_drawn_is_nothing_found_and_no_made_up_share(self):
        report = face_report(FACES, [])
        self.assertEqual(set(report["walls_found"].values()), {0})
        self.assertEqual(set(report["drawn_correct"].values()), {None})
        distances = report["drawn_distance_m"]
        self.assertEqual([distances["median"], distances["p95"]], [None, None])

    def test_splitting_a_line_changes_nothing(self):
        faces = [[((0, 0), (4, 0))]]
        right, wrong = ((0, 0), (1.1, 0)), ((2, 0.3), (3, 0.3))
        pieces = [((2 + i / 100, 0.3), (2 + (i + 1) / 100, 0.3)) for i in range(100)]
        whole, split = (face_report(faces, [right, *x]) for x in ([wrong], pieces))
        for key, value in whole["drawn_distance_m"].items():
            self.assertAlmostEqual(split["drawn_distance_m"][key], value)
        self.assertAlmostEqual(whole["drawn_distance_m"]["median"], 0)
        self.assertAlmostEqual(whole["drawn_distance_m"]["p95"], 0.3)
        self.assertAlmostEqual(split["drawn_correct"]["5cm"], whole["drawn_correct"]["5cm"])

    def test_a_line_across_every_face_counts_as_drawn_but_not_measured(self):
        distances = face_report(FACES, [line(0), ((1, 0), (1, 3))])["drawn_distance_m"]
        self.assertAlmostEqual(distances["measured_length"], 4)
        self.assertAlmostEqual(distances["drawn_length"], 7)

    def test_a_diagonal_wall_compares_opposite_points(self):
        # Rounding its two faces apart once gave them 40 and 41 samples.
        a, turn = (0.1, 0.2), math.radians(1)
        wall = (a, (a[0] + math.cos(turn), a[1] + math.sin(turn)))
        faces = wall_faces([wall], 0, 0.3)
        for drawn in faces[0]:
            report = face_report(faces, [drawn])
            self.assertAlmostEqual(report["walls_found"]["5cm"], 1)
            self.assertAlmostEqual(report["faces_found"]["15cm"], 0.5)

    def test_invalid_walls_are_refused(self):
        for args in (([OUTER], 2, 0.1), ([OUTER], 1, float("nan")), ([OUTER], 1, -1)):
            with self.assertRaises(ValueError):
                wall_faces(*args)
