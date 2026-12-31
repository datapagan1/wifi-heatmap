import tempfile
import unittest
from pathlib import Path

from tools.evaluation.cid_sims_depth import (
    associations,
    calibration,
    interpolate_poses,
    native_points,
    native_rays,
    read_depth,
    read_poses,
    select_frames,
    timestamp_ns,
    voxel_centroids,
)

try:
    import numpy as np
    import scipy  # noqa: F401
    import yaml  # noqa: F401
    from PIL import Image
except ImportError:
    np = None


class SelectionTest(unittest.TestCase):
    def test_exact_timestamp_pair_and_earlier_tie(self):
        times, pairs = associations(
            "1.000001 1.000001\n1.100001 1.100001\n1.200001 1.200001\n1.300001 1.300001\n"
        )
        self.assertEqual(times[0], 1_000_001_000)
        self.assertEqual(select_frames(times, 3, 0), [0, 1, 3])
        self.assertEqual(pairs[1], ("1.100001", "1.100001"))
        self.assertEqual(timestamp_ns("1677483109.746512"), 1677483109746512000)
        for bad in ("1.000001 1.000002\n", "1e0 1.0\n", "1.0 1.0\n1.0 1.0\n"):
            with self.assertRaises(ValueError):
                associations(bad)

    def test_duplicate_selected_frames_refused(self):
        with self.assertRaises(ValueError):
            select_frames([1, 2, 3, 100], 4, 0)


@unittest.skipIf(np is None, "optional NumPy/SciPy/Pillow/PyYAML")
class NativeDepthTest(unittest.TestCase):
    def test_radial_tangential_inverse_and_metric_points(self):
        rays, error = native_rays(3, 3, [4, 5, 1, 1], [-0.04, 0.03, 0.001, -0.002])
        self.assertLess(error, 1e-8)
        np.testing.assert_array_equal(rays[1, 1], [0, 0, 1])
        depth = np.zeros((3, 3), dtype=np.uint16)
        depth[1, 1] = 2000
        depth[0, 0] = 599
        depth[0, 1] = 6001
        point = native_points(depth, rays, np.eye(3), np.array([1, 2, 3]))
        np.testing.assert_allclose(point, [[1, 2, 5]])

    def test_exact_pose_interpolation_and_no_extrapolation(self):
        times, poses = read_poses("1.000000 0 0 0 0 0 0 1\n1.020000 2 0 0 0 0 1 0\n")
        r, t = interpolate_poses(times, poses, [1_010_000_000])
        np.testing.assert_allclose(t, [[1, 0, 0]])
        np.testing.assert_allclose(r[0] @ np.array([1.0, 0.0, 0.0]), [0, 1, 0], atol=1e-12)
        with self.assertRaises(ValueError):
            interpolate_poses(times, poses, [2_000_000_000])

    def test_calibration_and_uint16_native_png(self):
        # Synthetic OpenCV YAML, not publisher data.
        data = b"""%YAML:1.0
cam_width: 640
cam_height: 480
depth_factor: 1000
cam_k: !!opencv-matrix
  rows: 4
  cols: 1
  dt: d
  data: [100.,100.,319.5,239.5]
cam_d: !!opencv-matrix
  rows: 4
  cols: 1
  dt: d
  data: [0.,0.,0.,0.]
T_DtoC: !!opencv-matrix
  rows: 4
  cols: 4
  dt: d
  data: [1.,0.,0.,0.,
\t0.,1.,0.,0.,
\t0.,0.,1.,0.,
\t0.,0.,0.,1.]
"""
        k, d = calibration(data)
        np.testing.assert_array_equal(k, [100, 100, 319.5, 239.5])
        np.testing.assert_array_equal(d, np.zeros(4))
        with self.assertRaises(ValueError):
            calibration(data.replace(b"depth_factor: 1000", b"depth_factor: 500"))
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "depth.png"
            a = np.zeros((480, 640), np.uint16)
            a[2, 3] = 2345
            Image.fromarray(a).save(path)
            b, sha = read_depth(path)
            np.testing.assert_array_equal(a, b)
            self.assertEqual(len(sha), 64)
            Image.fromarray(a.astype(np.uint8)).save(path)
            with self.assertRaises(ValueError):
                read_depth(path)

    def test_voxel_centroids_include_negative_coordinates_and_no_trimming(self):
        points = np.array([[0.001, 0, 0], [0.03, 0, 0], [-0.001, 0, 0], [100, 0, -10]])
        np.testing.assert_allclose(
            voxel_centroids(points), [[-0.001, 0, 0], [0.0155, 0, 0], [100, 0, -10]]
        )
