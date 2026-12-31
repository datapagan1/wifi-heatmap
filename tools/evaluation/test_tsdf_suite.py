import tempfile
import unittest
from pathlib import Path

from tools.evaluation.tsdf_suite import observed_route, stage


class TsdfSuiteTest(unittest.TestCase):
    def test_route_uses_supplied_positions_and_keeps_return_visits(self):
        def pose(x):
            return {"camera_to_anchor": [[1, 0, 0, x], [0, 1, 0, 2], [0, 0, 1, 3], [0, 0, 0, 1]]}

        self.assertEqual(
            observed_route([pose(1), pose(1), pose(4), pose(1)]), [[1, 2, 3], [4, 2, 3], [1, 2, 3]]
        )

    def test_cost_stage_is_separate_and_refuses_overwrite(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            result = stage(path, "split", "tools.evaluation.fixture", "--split-manifest")
            self.assertGreater(result["seconds"], 0)
            self.assertGreater(result["peak_rss_kib"], 0)
            self.assertTrue((path / "split.stdout").is_file())
            with self.assertRaises(FileExistsError):
                stage(path, "split", "tools.evaluation.fixture", "--split-manifest")
