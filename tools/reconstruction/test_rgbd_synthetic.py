import json
import tempfile
import unittest
from pathlib import Path

from tools.reconstruction import rgbd_chain, rgbd_export, rgbd_synthetic

SEQUENCE = "synthetic-11000"


class SyntheticSourceTest(unittest.TestCase):
    def test_bad_schedule_calibration_or_path_refused_before_images(self):
        c, digest = rgbd_chain.calibration(SEQUENCE)
        frames = [dict(timestamp_ns=10**9 + i * 10**9 // 30) for i in range(1561)]
        source = dict(
            schema_version=1,
            sequence=SEQUENCE,
            fps=30,
            calibration=c,
            calibration_sha256=digest,
            frames=frames,
        )
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "source.json"

            def check(value, error):
                path.write_text(json.dumps(value))
                with self.assertRaisesRegex(ValueError, error):
                    rgbd_synthetic.checked_source(path.parent, rgbd_export.digest(path), SEQUENCE)

            check(source | {"frames": frames[:-1]}, "schedule")
            check(source | {"calibration_sha256": "0" * 64}, "calibration")
            frames[0]["rgb_file"] = "../reference.json"
            check(source, "filename")
