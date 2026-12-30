import importlib.util
from pathlib import Path
import tempfile
import unittest

from tools.reconstruction.tumvi import read_csv, evaluate, IMU_HEADER, POSE_HEADER


@unittest.skipUnless(
    all(importlib.util.find_spec(m) for m in ("numpy", "scipy")), "Optional NumPy/SciPy required"
)
class TUMVIReplayTest(unittest.TestCase):
    def make(self, p, start, period, count, header, values, gap=False):
        rows = [",".join(header)]
        for i in range(count):
            if gap and 1800 <= i < 1840:
                continue
            rows.append(str(start + i * period) + "," + values)
        p.write_text("\n".join(rows) + "\n")

    def test_exact_native_timestamp_and_proxy_evaluation(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            imu = path / "imu.csv"
            pose = path / "mocap.csv"
            start = 1520530308181901469
            self.make(imu, start, 5_000_000, 3500, IMU_HEADER, "0,0,0,0,0,9.81")
            self.make(pose, start, 8_000_000, 2200, POSE_HEADER, "0,0,0,1,0,0,0")
            ts, _ = read_csv(imu, IMU_HEADER)
            self.assertEqual(int(ts[0]), start)
            self.assertEqual(int(ts[1] - ts[0]), 5_000_000)
            result = evaluate(imu, pose)
            self.assertGreater(result["evaluated_pose_samples"], 2200)
            self.assertTrue(result["gross_outlier_rejected"])
            self.assertTrue(result["cv_gross_outlier_rejected"])
            self.assertLess(result["results"]["eskf"]["ate_rmse_m"], 0.2)
            self.assertEqual(result["source_sha256"].keys(), {"imu", "mocap"})
            self.make(imu, start, 5_000_000, 3500, IMU_HEADER, "0,0,0,0,0,9.81", gap=True)
            with self.assertRaisesRegex(ValueError, "Discontinuous"):
                evaluate(imu, pose)

    def test_header_timestamp_and_finite_checks(self):
        with tempfile.TemporaryDirectory() as temp:
            file = Path(temp) / "data.csv"
            file.write_text("invalid\n")
            with self.assertRaisesRegex(ValueError, "header"):
                read_csv(file, IMU_HEADER)
            file.write_text(",".join(IMU_HEADER) + "\n100,0,0,0,0,0,9.81\n100,0,0,0,0,0,9.81\n")
            with self.assertRaisesRegex(ValueError, "Nonmonotonic"):
                read_csv(file, IMU_HEADER)
            file.write_text(",".join(IMU_HEADER) + "\n100,0,0,nan,0,0,9.81\n101,0,0,0,0,0,9.81\n")
            with self.assertRaisesRegex(ValueError, "nonfinite"):
                read_csv(file, IMU_HEADER)


if __name__ == "__main__":
    unittest.main()
