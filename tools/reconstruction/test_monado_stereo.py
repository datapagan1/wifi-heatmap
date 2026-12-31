import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

from tools.reconstruction.monado_stereo import (
    calibration,
    estimate,
    radial_limit,
    selected_grid,
    virtual_camera,
)
from tools.reconstruction.stereo_vo import camera_index, features


@unittest.skipUnless(importlib.util.find_spec("numpy"), "Requires numpy")
class MonadoIndexTest(unittest.TestCase):
    def test_explicit_offset_and_integer_grid(self):
        epoch = 8_464_472_362_231
        times = [epoch + i * 1_000_000_000 // 30 for i in range(301)]
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "data.csv"
            p.write_text(
                "#timestamp [ns],filename\n" + "\n".join(f"{t},{t + 1626959}.png" for t in times)
            )
            with self.assertRaises(ValueError):
                camera_index(p)
            a = camera_index(p, filename_offset_ns=1626959)
            got = selected_grid(a, a, start_seconds=1, duration_seconds=2)
            self.assertEqual(len(got), 9)
            self.assertEqual(got[0], epoch + 1_000_000_000)
            self.assertEqual(got[-1], epoch + 3_000_000_000)
            self.assertLessEqual(
                max(abs(t - got[0] - i * 250_000_000) for i, t in enumerate(got)), 16_666_667
            )
            b = dict(a)
            del b[times[45]]
            with self.assertRaises(ValueError):
                selected_grid(b, b, start_seconds=1, duration_seconds=2)
            with self.assertRaises(ValueError):
                selected_grid(a, b, start_seconds=1, duration_seconds=2)


@unittest.skipUnless(
    all(importlib.util.find_spec(m) for m in ("numpy", "scipy", "cv2")),
    "Optional stereo dependencies",
)
class MonadoCalibrationTest(unittest.TestCase):
    def test_calibration_direction_and_native_luma(self):
        import cv2
        import numpy as np

        def transform(x):
            return dict(px=x, py=0, pz=0, qx=0, qy=0, qz=0, qw=1)

        intr = dict(
            camera_type="pinhole-radtan8",
            intrinsics=dict(
                fx=270, fy=270, cx=320, cy=240, k1=0, k2=0, p1=0, p2=0, k3=0, k4=0, k5=0, k6=0
            ),
        )
        data = dict(
            value0=dict(
                resolution=[[640, 480], [640, 480]],
                cam_time_offset_ns=0,
                imu_update_rate=1000,
                T_imu_cam=[transform(0), transform(0.1)],
                intrinsics=[intr, intr],
                calib_accel_bias=[0] * 9,
                calib_gyro_bias=[0] * 12,
                accel_noise_std=[0.016] * 3,
                gyro_noise_std=[0.000282] * 3,
                accel_bias_std=[0.001] * 3,
                gyro_bias_std=[0.0001] * 3,
            )
        )
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "calib.json"
            p.write_text(json.dumps(data))
            cams, t, noise = calibration(p)
            np.testing.assert_allclose(t[:3, 3], [-0.1, 0, 0])
            self.assertEqual(noise, [0.016, 0.000282, 0.001, 0.0001])
            mapping = virtual_camera(cams[0])
            self.assertEqual(mapping[3].shape, (512, 512))
            image = Path(tmp) / "luma.png"
            self.assertTrue(cv2.imwrite(str(image), np.zeros((480, 640), np.uint8)))
            kp, d = features(
                image, mapping, cv2.SIFT_create(), native_size=(640, 480), native_bits=8
            )
            self.assertEqual(kp.shape, (0, 2))
            self.assertEqual(d.shape, (0, 128))
            with self.assertRaises(ValueError):
                features(image, mapping, cv2.SIFT_create())
            # Exercise the actual estimator boundary on native luma with
            # no features. The default envelope stays unchanged and only
            # the explicit research variant records its matcher settings.
            epoch = 8_464_472_362_231
            times = [epoch + i * 1_000_000_000 // 30 for i in range(32)]
            offset = 1626959
            for camera in ("cam0", "cam1"):
                folder = Path(tmp) / "mav0" / camera
                (folder / "data").mkdir(parents=True)
                (folder / "data.csv").write_text(
                    "#timestamp [ns],filename\n"
                    + "\n".join(f"{time},{time + offset}.png" for time in times)
                )
                for time in times:
                    (folder / "data" / f"{time + offset}.png").write_bytes(image.read_bytes())
            kwargs = dict(filename_offset_ns=offset, start_seconds=0, duration_seconds=1)
            baseline = estimate(tmp, p, **kwargs)
            guided = estimate(tmp, p, **kwargs, guided_stereo=True)
            self.assertEqual(len(baseline["edges"]), 4)
            self.assertEqual(
                guided.pop("stereo_matching"),
                dict(
                    method="epipolar_guided_mutual_ratio",
                    max_symmetric_point_line_distance_px=2.0,
                    ratio=0.75,
                ),
            )
            self.assertEqual(baseline, guided)
            data["value0"]["cam_time_offset_ns"] = 1
            p.write_text(json.dumps(data))
            with self.assertRaises(ValueError):
                calibration(p)

    def test_folded_radial_pixels_are_masked(self):
        import numpy as np

        k = np.array([[270.0, 0, 320.0], [0, 270.0, 240.0], [0, 0, 1.0]])
        d = np.array([-1.0, 0, 0, 0, 0, 0, 0, 0])
        self.assertAlmostEqual(radial_limit(d), 1 / np.sqrt(3))
        _, mx, my, mask = virtual_camera((k, d, np.eye(4)))
        # Near r=1, folded rays land back inside the source image, but are invalid.
        self.assertTrue(2 <= mx[256, 445] < 638 and 2 <= my[256, 445] < 478)
        self.assertEqual(mask[256, 445], 0)
        self.assertEqual(mask[256, 256], 255)
        self.assertEqual(radial_limit(np.zeros(8)), float("inf"))
