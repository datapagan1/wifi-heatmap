import hashlib
import json
import tempfile
import unittest
from dataclasses import asdict
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from tools.evaluation import revisit_score
from tools.reconstruction import revisit_run, rgbd_chain, rgbd_export
from tools.reconstruction.revisit_graph import Scales


class RevisitRunTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import numpy as np
            import scipy.optimize  # noqa: F401
        except ImportError:
            raise unittest.SkipTest("NumPy/SciPy unavailable") from None
        cls.np = np

    def write(self, name, data):
        path = self.directory / name
        payload = json.dumps(data, allow_nan=False).encode()
        path.write_bytes(payload)
        return path, hashlib.sha256(payload).hexdigest()

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)
        times = [1_000_000_000 + i * 100_000_000 for i in range(201)]

        def step(a, b):
            pose = self.np.eye(4)
            pose[0, 3] = -0.01
            return pose, {}

        rows = rgbd_export.native_report(times, times, step)
        keys = rgbd_chain.keyframe_chain(rows, rgbd_chain.pairs(times, times, keyframes=True))
        for row in rows + keys:
            for kind in ("rgb", "depth"):
                t = row[f"{kind}_ns"]
                row[f"{kind}_file"] = f"{kind}/{t // 10**9}.{t % 10**9:09d}.png"
                row[f"{kind}_sha256"] = "0" * 64
        _, native_sha = self.write("native.json", rows)
        calibration, digest = rgbd_chain.calibration("freiburg1_room")
        self.manifest = dict(
            schema_version=1,
            sequence="freiburg1_room",
            calibration=calibration,
            calibration_sha256=digest,
            native_report_sha256=native_sha,
            keyframes=keys,
        )
        _, self.manifest_sha = self.write("manifest.json", self.manifest)
        self.proposals = dict(
            limits=dict(gap_ns=20_000_000_000, jump_share=0.15),
            groups=1,
            source=dict(
                manifest_sha256=self.manifest_sha,
                native_report_sha256=native_sha,
                calibration_sha256=digest,
                pictures=[
                    {k: row[k] for k in ("target_ns", "rgb_ns", "depth_ns", "pose_refusal")}
                    for row in keys
                ],
            ),
            pairs=[
                dict(
                    earlier=0,
                    later=20,
                    reason=None,
                    group=0,
                    inliers=50,
                    median_inlier_error_px=0.5,
                    later_in_earlier=keys[-1]["camera_to_anchor"],
                )
            ],
        )
        self.settings, self.settings_sha = self.write(
            "settings.json", asdict(Scales(0.05, 0.04, 0.05, 0.04, 16.8))
        )

    def run_graph(self):
        path, sha = self.write("revisits.json", self.proposals)
        return revisit_run.run(
            self.directory, self.manifest_sha, path, sha, self.settings, self.settings_sha
        )

    def test_numeric_only_reproducible_candidate(self):
        # No PNGs or reference are present. No image matching may be invoked.
        with patch("tools.reconstruction.revisit.match", side_effect=AssertionError):
            result = self.run_graph()
        self.assertEqual(len(result["baseline"]), 21)
        self.assertEqual(result["result"]["status"], "candidate")
        self.assertTrue(result["result"]["selected"][0]["applied"])
        self.assertEqual(result["recognition_limits"]["jump_share"], 0.15)
        self.assertEqual(result["result"]["poses"][0], result["baseline"][0])
        self.assertEqual(result, self.run_graph())

    def test_wrong_digest_refused_before_solve(self):
        path, sha = self.write("revisits.json", self.proposals)
        with patch("tools.reconstruction.revisit_graph.solve_graph", side_effect=AssertionError):
            for manifest, proposals, conf in [
                ("0" * 64, sha, self.settings_sha),
                (self.manifest_sha, "0" * 64, self.settings_sha),
                (self.manifest_sha, sha, "0" * 64),
            ]:
                with self.assertRaises(ValueError):
                    revisit_run.run(self.directory, manifest, path, proposals, self.settings, conf)

    def test_rehashed_wrong_pair_denominator_and_provenance(self):
        with patch("tools.reconstruction.revisit_graph.solve_graph", side_effect=AssertionError):
            self.proposals["source"]["pictures"][0]["rgb_ns"] += 1
            with self.assertRaisesRegex(ValueError, "provenance"):
                self.run_graph()
            self.proposals["source"]["pictures"][0]["rgb_ns"] -= 1
            self.proposals["pairs"] = []
            with self.assertRaisesRegex(ValueError, "denominator"):
                self.run_graph()

    def test_explicit_non_fr1_graph_and_score_lock(self):
        # Fabricated metadata only. No held-out publisher images or poses.
        sequence = "freiburg3_long_office_household"
        calibration, digest = rgbd_chain.calibration(sequence)
        self.manifest.update(sequence=sequence, calibration=calibration, calibration_sha256=digest)
        _, self.manifest_sha = self.write("manifest.json", self.manifest)
        self.proposals["source"].update(
            manifest_sha256=self.manifest_sha, calibration_sha256=digest
        )
        result = self.run_graph()
        result["tools_commit"] = "a" * 64
        graph, graph_sha = self.write("graph.json", result)
        proposals, proposals_sha = self.write("revisits.json", self.proposals)
        reference = self.directory / "synthetic-reference.txt"
        reference.write_text(
            "".join(f"{1 + i / 10:.1f} {i / 100:.2f} 0 0 0 0 0 1\n" for i in range(201))
        )
        reference_sha = hashlib.sha256(reference.read_bytes()).hexdigest()
        args = SimpleNamespace(
            export=self.directory,
            proposals=proposals,
            proposals_sha256=proposals_sha,
            settings=self.settings,
            settings_sha256=self.settings_sha,
            graph=graph,
            graph_sha256=graph_sha,
            reference=reference,
        )
        native_sha = self.manifest["native_report_sha256"]
        # These failures must happen before the reference path is accessed.
        args.reference = self.directory / "nonexistent.txt"
        with self.assertRaisesRegex(ValueError, "Native digest"):
            revisit_score.score_locked(args, "b" * 64, self.manifest_sha, "0" * 64, reference_sha)
        args.reference = reference
        with self.assertRaises(ValueError):
            revisit_score.score_locked(args, "b" * 64, self.manifest_sha, native_sha, "0" * 64)
        scored = revisit_score.score_locked(
            args, "b" * 64, self.manifest_sha, native_sha, reference_sha
        )
        self.assertEqual(scored["manifest_sha256"], self.manifest_sha)
        self.assertEqual(scored["native_sha256"], native_sha)
        self.assertEqual(scored["reference_sha256"], reference_sha)
        self.assertEqual(scored["before"]["scored"], 21)
        self.assertEqual(scored["revisit_verdict"]["applied"]["correct"], 1)
        self.assertEqual(scored["graph_status"], "candidate")

    def test_v3_serialized_graph_to_score(self):
        # Fabricated numeric camera schedule and truth, never publisher data.
        try:
            import cv2
            import scipy
        except ImportError:
            self.skipTest("OpenCV/SciPy required")
        from tools.reconstruction import revisit, revisit_graph

        sequence = "freiburg3_long_office_household"
        revision = "a" * 64
        archive_sha, lock_sha = "1" * 64, "2" * 64
        calibration, digest = rgbd_chain.calibration(sequence)
        native = json.loads((self.directory / "native.json").read_bytes())
        times = [r["rgb_ns"] for r in native]
        policy = dict(
            rgb_ns=times, depth_ns=times, prefix_rgb_rows=0, max_native_gap_ns=110_000_000
        )
        self.manifest.update(
            sequence=sequence,
            calibration=calibration,
            calibration_sha256=digest,
            archive_sha256=archive_sha,
            source_lock_sha256=lock_sha,
            tools_commit=revision,
            opencv_version="5.1.0",
            numpy_version="2.3.5",
            timing_policy=policy,
            implementation_sha256={
                Path(m.__file__).name: rgbd_export.digest(m.__file__)
                for m in (rgbd_chain, rgbd_export.rgbd_odometry, rgbd_export.stereo_vo, rgbd_export)
            },
        )
        _, self.manifest_sha = self.write("manifest.json", self.manifest)
        self.proposals["limits"] = revisit.LIMITS
        self.proposals["source"].update(
            manifest_sha256=self.manifest_sha,
            calibration_sha256=digest,
            tools_commit=revision,
            opencv_version="5.1.0",
            numpy_version="2.3.5",
            implementation_sha256=rgbd_export.digest(revisit.__file__),
        )
        self.settings, self.settings_sha = self.write(
            "settings.json",
            asdict(
                revisit_graph.Scales(
                    0.02976214674531222, 0.0216400535163002, 0.05, 0.03490658503988659, 16.8
                )
            ),
        )
        reference = self.directory / "synthetic-reference.txt"
        reference.write_text(
            "".join(f"{1 + i / 10:.1f} {i / 100:.2f} 0 0 0 0 0 1\n" for i in range(201))
        )
        reference_sha = hashlib.sha256(reference.read_bytes()).hexdigest()
        with (
            patch.object(rgbd_chain, "v3_a_timing", return_value=policy),
            patch.object(
                revisit_score, "V3_A_LOCKS", {sequence: (archive_sha, lock_sha, reference_sha)}
            ),
            patch.object(revisit_score, "V3_A_SETTINGS_SHA", self.settings_sha),
            patch.object(cv2, "__version__", "5.1.0"),
            patch.object(self.np, "__version__", "2.3.5"),
            patch.object(scipy, "__version__", "1.17.0"),
        ):
            graph_result = self.run_graph()
            graph_result["tools_commit"] = revision
            graph, graph_sha = self.write("graph.json", graph_result)
            proposals, proposals_sha = self.write("revisits.json", self.proposals)
            args = SimpleNamespace(
                export=self.directory,
                proposals=proposals,
                proposals_sha256=proposals_sha,
                settings=self.settings,
                settings_sha256=self.settings_sha,
                graph=graph,
                graph_sha256=graph_sha,
                reference=reference,
            )
            native_sha = self.manifest["native_report_sha256"]
            scored = revisit_score.score_locked(
                args, revision, self.manifest_sha, native_sha, reference_sha
            )
            self.assertEqual(
                scored["original_v2_source_eligibility"], "ineligible_fixed_first_anchor"
            )
            self.assertEqual(scored["before"]["scored"], 21)
            self.assertEqual(scored["revisit_verdict"]["applied"]["correct"], 1)
            self.assertEqual(scored["graph_status"], "candidate")
            # A changed limit must fail before reading reference even when both
            # prediction and graph carry the same modified limit.
            self.proposals["limits"] = dict(revisit.LIMITS, jump_share=0.11)
            proposals, args.proposals_sha256 = self.write("revisits.json", self.proposals)
            graph_result["recognition_limits"] = self.proposals["limits"]
            graph_result["proposals_sha256"] = args.proposals_sha256
            graph, args.graph_sha256 = self.write("graph.json", graph_result)
            args.reference = self.directory / "missing.txt"
            with self.assertRaisesRegex(ValueError, "V3 A input"):
                revisit_score.score_locked(
                    args, revision, self.manifest_sha, native_sha, reference_sha
                )
