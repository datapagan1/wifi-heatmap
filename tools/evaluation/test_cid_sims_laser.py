import struct
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.evaluation.cid_sims_laser import (
    checked_reference,
    digests,
    parse_las_header,
    score_surface,
)

try:
    import numpy as np
    import scipy  # noqa: F401
except ImportError:
    np = None


def las(points):
    header = bytearray(227)
    header[:4] = b"LASF"
    header[24:26] = b"\x01\x02"
    struct.pack_into("<HI", header, 94, 227, 227)
    struct.pack_into("<BHI", header, 104, 0, 36, len(points))
    struct.pack_into("<3d", header, 131, 0.01, 0.01, 0.01)
    struct.pack_into("<3d", header, 155, -1, 2, 3)
    struct.pack_into("<6d", header, 179, 2, -2, 5, 1, 4, 2)
    return bytes(header) + b"".join(struct.pack("<3i", *xyz) + bytes(24) for xyz in points)


class HeaderTest(unittest.TestCase):
    def test_strict_las_header_and_no_trailing_data(self):
        data = las([(0, 0, 0), (10, -5, 25)])
        meta = parse_las_header(data[:227], len(data))
        self.assertEqual(meta["count"], 2)
        self.assertEqual(meta["stride"], 36)
        for offset, value in ((0, 0), (25, 4), (104, 128), (105, 12)):
            broken = bytearray(data[:227])
            broken[offset] = value
            with self.assertRaises(ValueError):
                parse_las_header(broken, len(data))
        with self.assertRaises(ValueError):
            parse_las_header(data[:227], len(data) + 1)

    @unittest.skipIf(np is None, "optional NumPy/SciPy")
    def test_publisher_digest_checked_before_signed_xyz_decode(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "ref.las"
            payload = las([(0, 0, 0), (10, -5, 25)])
            path.write_bytes(payload)
            md5 = digests(path)["md5"]
            with (
                patch("tools.evaluation.cid_sims_laser.REFERENCE_BYTES", len(payload)),
                patch("tools.evaluation.cid_sims_laser.REFERENCE_MD5", md5),
                patch("tools.evaluation.cid_sims_laser.REFERENCE_POINTS", 2),
            ):
                points, identity = checked_reference(path)
                np.testing.assert_allclose(points, [[-1, 2, 3], [-0.9, 1.95, 3.25]])
                self.assertEqual(identity["md5"], md5)
                path.write_bytes(payload[:-1] + b"\x01")
                with self.assertRaisesRegex(ValueError, "MD5"):
                    checked_reference(path)


@unittest.skipIf(np is None, "optional NumPy/SciPy")
class ScoreTest(unittest.TestCase):
    def test_forward_all_reverse_rows_fixed_and_no_fit(self):
        truth = np.array([[i, 0, 0] for i in range(65)], float)
        prediction = np.array([[i + 0.04, 0, 0] for i in (1, 32, 64)], float)
        report = score_surface(truth, prediction)
        self.assertEqual(report["forward"]["count"], 3)
        self.assertAlmostEqual(report["forward"]["median_m"], 0.04)
        self.assertEqual(report["forward"]["within"]["0.05"], 1)
        self.assertEqual(report["reverse"]["count"], 3)
        self.assertAlmostEqual(report["reverse"]["within"]["0.05"], 2 / 3)
        shifted = score_surface(truth, prediction + [0, 2, 0])
        self.assertGreater(shifted["forward"]["median_m"], 2)
        self.assertEqual(shifted["forward"]["within"]["0.2"], 0)

    def test_empty_and_malformed_prediction(self):
        truth = np.zeros((33, 3))
        result = score_surface(truth, np.empty((0, 3)))
        self.assertIsNone(result["forward"]["median_m"])
        self.assertEqual(result["reverse"]["count"], 2)
        self.assertEqual(result["reverse"]["within"]["0.1"], 0)
        for bad in (np.array([[np.nan, 0, 0]]), np.zeros((2, 2)), np.zeros((1, 3), complex)):
            with self.assertRaises(ValueError):
                score_surface(truth, bad)
