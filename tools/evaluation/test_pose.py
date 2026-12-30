import json
from pathlib import Path
import tempfile
import unittest

from tools.evaluation.fixture import write_fixture
from tools.evaluation.pose import generate_drift, load_overrides, pose_report
from tools.reconstruction.tsdf import fixture_frames


class PoseBenchmarkTest(unittest.TestCase):
    def make_fixture(self, root):
        path = root / "fixture"
        write_fixture(path, 8, 8, layout="heldout")
        return path

    def test_exact_zero_drift_and_same_depth_inputs(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            fixture = self.make_fixture(root)
            output = root / "poses.json"
            before = {p.name: p.read_bytes() for p in fixture.iterdir()}
            generate_drift(fixture, output, 0, 0)
            report = pose_report(fixture, output)
            self.assertEqual(report["matched_poses"], 32)
            self.assertEqual(report["expected_consecutive_pairs"], 31)
            self.assertEqual(report["expected_wifi_pose_links"], 8)
            self.assertAlmostEqual(report["absolute_translation_m"]["max"], 0)
            self.assertAlmostEqual(report["absolute_rotation_deg"]["max"], 0, places=5)
            self.assertEqual(
                list(fixture_frames(fixture)), list(fixture_frames(fixture, pose_overrides=output))
            )
            self.assertEqual(before, {p.name: p.read_bytes() for p in fixture.iterdir()})
            with self.assertRaises(FileExistsError):
                generate_drift(fixture, output, 0, 0)
            with self.assertRaisesRegex(ValueError, "outside"):
                generate_drift(fixture, fixture / "bad.json", 0.5, 6)

    def test_known_final_translation_and_orientation_and_wifi_link(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            fixture = self.make_fixture(root)
            output = root / "poses.json"
            generate_drift(fixture, output, 0.5, 6)
            report = pose_report(fixture, output)
            self.assertAlmostEqual(report["absolute_translation_m"]["max"], 0.5)
            self.assertAlmostEqual(report["absolute_rotation_deg"]["max"], 6)
            self.assertAlmostEqual(report["wifi_horizontal_projection_m"]["max"], 0.5)
            self.assertGreater(report["consecutive_translation_m"]["max"], 0)
            a = list(fixture_frames(fixture))
            b = list(fixture_frames(fixture, pose_overrides=output))
            for truth, estimated in zip(a, b):
                self.assertEqual(truth[:4], estimated[:4])
                self.assertEqual(truth[-1], estimated[-1])
            self.assertNotEqual(a[-1][4], b[-1][4])

    def test_missing_poses_do_not_bridge_or_fallback(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            fixture = self.make_fixture(root)
            output = root / "poses.json"
            generate_drift(fixture, output, 0.5, 6)
            data = json.loads(output.read_text())
            del data["poses"][4]  # The first camera view of the second route stop.
            output.write_text(json.dumps(data))
            result = pose_report(fixture, output)
            self.assertEqual(result["matched_poses"], 31)
            self.assertEqual(result["consecutive_translation_m"]["count"], 29)
            self.assertEqual(result["wifi_horizontal_projection_m"]["count"], 7)
            with self.assertRaisesRegex(ValueError, "cover every"):
                list(fixture_frames(fixture, pose_overrides=output))

    def test_wrong_fixture_and_duplicate_refuse(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            fixture = self.make_fixture(root)
            output = root / "poses.json"
            generate_drift(fixture, output, 0.5, 6)
            data = json.loads(output.read_text())
            data["poses"].append(data["poses"][0])
            output.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "duplicate"):
                load_overrides(fixture, output)
            data["poses"].pop()
            data["fixture_sha256"] = "0" * 64
            output.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "mismatch"):
                load_overrides(fixture, output)


if __name__ == "__main__":
    unittest.main()
