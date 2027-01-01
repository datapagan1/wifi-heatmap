import copy
import json
import unittest
from dataclasses import asdict

from tools.evaluation.revisit_score import evaluate, verify_candidate
from tools.reconstruction.revisit_graph import Scales


class RevisitScoreTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import numpy as np
            import scipy.spatial.transform  # noqa: F401
        except ImportError:
            raise unittest.SkipTest("NumPy/SciPy unavailable") from None
        cls.np = np

    def pose(self, x):
        p = self.np.eye(4)
        p[0, 3] = x
        return p.tolist()

    def fixture(self):
        times = [1_000_000_000 + i * 1_000_000_000 for i in range(21)]
        keys = [dict(target_ns=t, rgb_ns=t) for t in times]
        baseline = [self.pose(i * 0.11) for i in range(21)]
        candidate = [self.pose(i * 0.1) for i in range(21)]
        proposals = [
            dict(
                earlier=0,
                later=20,
                reason=None,
                group=0,
                later_in_earlier=self.pose(2),
                inliers=50,
                median_inlier_error_px=0.5,
            )
        ]
        selection = [dict(earlier=0, later=20, group=0, applied=True)]
        verified = dict(
            native_sha="native",
            limits={},
            recognition_source={},
            pictures=keys,
            times=times,
            poses=baseline,
            pairs=proposals,
        )
        settings = Scales(0.03, 0.02, 0.05, 0.035, 16.8)
        graph = dict(
            schema_version=1,
            manifest_sha256="manifest",
            native_report_sha256="native",
            proposals_sha256="revisits",
            settings_sha256="settings",
            scales=asdict(settings),
            recognition_limits={},
            recognition_source={},
            pictures=keys,
            times_ns=times,
            baseline=baseline,
            result=dict(poses=candidate, selected=selection, status="candidate"),
        )
        return verified, graph, settings, keys

    def test_fixed_anchor_improvement_and_verdict(self):
        verified, graph, settings, keys = self.fixture()
        candidate, selected = verify_candidate(
            verified, graph, "manifest", "revisits", settings, "settings"
        )
        refs = {t: self.np.array(self.pose(i * 0.1)) for i, t in enumerate(verified["times"])}
        result = evaluate(
            verified["times"],
            keys,
            verified["poses"],
            candidate,
            verified["pairs"],
            selected,
            refs.get,
        )
        self.assertAlmostEqual(result["absolute_harm"]["endpoint"]["translation_m"], -0.2)
        self.assertEqual(result["revisit_verdict"]["applied"]["correct"], 1)
        self.assertEqual(result["fixed_reference_arc_pieces"]["scored"], 1)
        self.assertIsNone(result["same_mark"])
        self.assertIsNone(result["geometry_score"])

    def test_malformed_locked_candidate_refused(self):
        verified, graph, settings, _ = self.fixture()

        def verify(change):
            altered = copy.deepcopy(graph)
            change(altered)
            verify_candidate(verified, altered, "manifest", "revisits", settings, "settings")

        changes = (
            lambda g: g.update(settings_sha256="other"),
            lambda g: g["baseline"][0][0].__setitem__(3, 0.3),
            lambda g: g["result"]["poses"].__setitem__(0, self.pose(0.1)),
            lambda g: g["result"]["poses"].__setitem__(1, None),
            lambda g: g["result"]["poses"][1][0].__setitem__(3, float("nan")),
            lambda g: g["result"]["selected"][0].update(later=19),
            lambda g: g["result"]["selected"][0].update(applied=False),
            lambda g: g["result"].update(status="solver_refused"),
        )
        for change in changes:
            with self.assertRaises(ValueError):
                verify(change)


class V3AProvenanceTest(unittest.TestCase):
    def test_exact_frozen_source_and_stages(self):
        try:
            import cv2
            import numpy as np
            import scipy
        except ImportError:
            self.skipTest("OpenCV/NumPy/SciPy required")
        from pathlib import Path
        from unittest.mock import patch

        from tools.evaluation import revisit_score as score
        from tools.reconstruction import revisit, revisit_graph, revisit_run, rgbd_export

        revision = "a" * 64
        sequence = "freiburg3_long_office_household"
        archive_sha, lock_sha, ref_sha = score.V3_A_LOCKS[sequence]

        def hashes(modules):
            return {
                Path(module.__file__).name: rgbd_export.digest(module.__file__)
                for module in modules
            }

        manifest = dict(
            sequence=sequence,
            archive_sha256=archive_sha,
            source_lock_sha256=lock_sha,
            tools_commit=revision,
            opencv_version="5.1.0",
            numpy_version="2.3.5",
            implementation_sha256=hashes(
                (
                    rgbd_export.rgbd_chain,
                    rgbd_export.rgbd_odometry,
                    rgbd_export.stereo_vo,
                    rgbd_export,
                )
            ),
        )
        verified = dict(
            limits=revisit.LIMITS,
            recognition_source=dict(
                tools_commit=revision,
                opencv_version="5.1.0",
                numpy_version="2.3.5",
                implementation_sha256=rgbd_export.digest(revisit.__file__),
            ),
        )
        graph = dict(
            tools_commit=revision,
            numpy_version="2.3.5",
            scipy_version="1.17.0",
            implementation_sha256=hashes(
                (revisit, revisit_graph, rgbd_export.rgbd_chain, revisit_run)
            ),
        )
        manifest, verified, graph = json.loads(json.dumps([manifest, verified, graph]))
        with (
            patch.object(cv2, "__version__", "5.1.0"),
            patch.object(np, "__version__", "2.3.5"),
            patch.object(scipy, "__version__", "1.17.0"),
        ):
            score.check_v3_a_provenance(
                manifest, verified, graph, revision, score.V3_A_SETTINGS_SHA, ref_sha
            )
            for i, changes in (
                (0, {"archive_sha256": "0" * 64}),
                (0, {"source_lock_sha256": "0" * 64}),
                (0, {"tools_commit": "b" * 64}),
                (0, {"implementation_sha256": {}}),
                (1, {"limits": {}}),
                (
                    1,
                    {
                        "recognition_source": verified["recognition_source"]
                        | {"tools_commit": "b" * 64}
                    },
                ),
                (2, {"scipy_version": "2.0"}),
                (2, {"implementation_sha256": {}}),
            ):
                variants = [manifest, verified, graph]
                variants[i] = variants[i] | changes
                with self.assertRaises(ValueError):
                    score.check_v3_a_provenance(
                        *variants, revision, score.V3_A_SETTINGS_SHA, ref_sha
                    )
            with self.assertRaises(ValueError):
                score.check_v3_a_provenance(manifest, verified, graph, revision, "0" * 64, ref_sha)
            with self.assertRaises(ValueError):
                score.check_v3_a_provenance(
                    manifest, verified, graph, revision, score.V3_A_SETTINGS_SHA, "0" * 64
                )
