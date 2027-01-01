import json
import tempfile
import unittest
from dataclasses import asdict
from pathlib import Path

from tools.evaluation import fixture, revisit_homes, revisit_native_homes, revisit_native_render
from tools.evaluation.revisit_native_homes import summary
from tools.reconstruction import revisit, revisit_run, rgbd_chain, rgbd_export


def homes():
    return [
        dict(
            layout=layout,
            seed=None,
            unchanged=stress,
            limits=dict(no_false_match=True, rms=True, each_piece=True),
            score=dict(revisit_verdict=dict(applied=dict(correct=0))),
        )
        for layout, stress in revisit_homes.roster("development").items()
    ]


class NativeHomesTest(unittest.TestCase):
    def verdict(self, home, **changes):
        rows = homes()
        for name, value in changes.items():
            target = rows[home]["limits"] if name in rows[home]["limits"] else rows[home]
            target[name] = value
        result = summary(rows, "development")
        return result["passed"], not result["strict_failures"]

    def test_every_home_must_hold_every_limit(self):
        self.assertEqual(self.verdict(0), (True, True))
        self.assertEqual(self.verdict(0, rms=False), (False, False))
        self.assertEqual(self.verdict(0, each_piece=False), (True, False))
        self.assertEqual(self.verdict(0, no_false_match=False), (False, False))

    def test_a_stress_home_must_stay_as_it_is(self):
        applied = dict(revisit_verdict=dict(applied=dict(correct=1)))
        for change in (dict(unchanged=False), dict(no_false_match=False), dict(score=applied)):
            self.assertEqual(self.verdict(11, **change), (False, False))

    def test_only_the_complete_roster_is_judged(self):
        with self.assertRaisesRegex(ValueError, "agreed order"):
            summary(homes()[:-1], "development")


class SavedChainTest(unittest.TestCase):
    """A made-up prediction for a real development layout, without any pictures."""

    item = ("random-11000", False)

    @classmethod
    def setUpClass(cls):
        try:
            import numpy as np
            import scipy.optimize  # noqa: F401
        except ImportError:
            raise unittest.SkipTest("NumPy/SciPy unavailable") from None
        layout, sequence = cls.item[0], revisit_native_render.sequence(cls.item[0])
        poses = {
            t: np.array(fixture.pose(*pose)[1], dtype=float)
            for t, *pose in revisit_native_render.schedule(layout, "walking-revisit")
        }
        names = {
            kind: {t: f"{kind}/{t // 10**9}.{t % 10**9:09d}.png" for t in poses}
            for kind in ("rgb", "depth")
        }
        hashes = {
            name: f"{i:064x}"
            for i, name in enumerate(n for k in names.values() for n in k.values())
        }
        calibration, digest = rgbd_chain.calibration(sequence)
        common = dict(
            schema_version=1, sequence=sequence, calibration=calibration, calibration_sha256=digest
        )

        def step(a, b):
            return np.linalg.inv(poses[b["rgb_ns"]]) @ poses[a["rgb_ns"]], {}

        native = rgbd_export.native_report(poses, poses, step)
        keys = rgbd_chain.keyframe_chain(native, rgbd_chain.pairs(poses, poses, keyframes=True))
        for row in native + keys:
            row.update(rgbd_export.frame_fields(row, names, hashes))
        frames = [
            dict(timestamp_ns=t)
            | {f"{kind}_file": names[kind][t] for kind in names}
            | {f"{kind}_sha256": hashes[names[kind][t]] for kind in names}
            for t in poses
        ]
        pictures = [
            {k: row[k] for k in ("target_ns", "rgb_ns", "depth_ns", "pose_refusal")} for row in keys
        ]
        pairs = [
            dict(earlier=i, later=j, reason="few_matches", group=None)
            for j in range(len(keys))
            for i in range(j - 19)
        ]
        cls.files = dict(
            source=common | dict(fps=30, frames=frames),
            native=native,
            manifest=common | dict(keyframes=keys),
            revisits=dict(
                limits=revisit.LIMITS,
                groups=0,
                pairs=pairs,
                source=dict(calibration_sha256=digest, pictures=pictures),
            ),
            settings=asdict(revisit_homes.SCALES),
        )

    def check(self, change=lambda files: None, after=lambda home: None):
        """Every hash is made to fit the changed files, so only their content can be refused."""
        files = json.loads(json.dumps(self.files))
        change(files)
        with tempfile.TemporaryDirectory() as temp:
            home, row = Path(temp) / self.item[0], {}
            home.mkdir()

            def write(name):
                row[f"{name}_sha256"] = revisit_native_homes.save(
                    home / f"{name}.json", files[name]
                )
                return row[f"{name}_sha256"]

            files["manifest"] = (
                dict(source_sha256=write("source"), native_report_sha256=write("native"))
                | files["manifest"]
            )
            files["revisits"]["source"].update(
                manifest_sha256=write("manifest"),
                native_report_sha256=files["manifest"]["native_report_sha256"],
            )
            write("revisits")
            write("settings")
            files["graph"] = revisit_run.run(*revisit_native_homes.chain(home, row))
            files["graph"]["result"].update(files.get("result", {}))
            write("graph")
            after(home)
            return revisit_native_homes.checked_home(
                Path(temp), self.item, row["source_sha256"], row
            )

    def test_the_complete_chain_is_accepted(self):
        manifest, verified, graph = self.check()
        self.assertEqual(len(manifest["keyframes"]), len(verified["poses"]))
        self.assertEqual(graph["status"], "no_accepted_group")

    def test_every_broken_link_is_refused(self):
        def other_picture(files):
            files["source"]["frames"][5]["rgb_sha256"] = "f" * 64

        def shorter(files):
            files["source"]["frames"] = files["source"]["frames"][:-30]

        def cut_native(files):
            files["native"].pop()

        def other_source(files):
            files["manifest"]["source_sha256"] = "0" * 64

        def moved_key(files):
            files["manifest"]["keyframes"][3]["camera_to_anchor"][0][3] += 0.01

        def other_schedule(files):
            files["manifest"]["keyframes"].pop()

        def missing_pair(files):
            files["revisits"]["pairs"].pop()

        for change in (
            other_picture,
            shorter,
            cut_native,
            other_source,
            moved_key,
            other_schedule,
            missing_pair,
            lambda files: files["revisits"]["limits"].update(jump_share=0.5),
            lambda files: files["settings"].update(loop_translation_m=0.06),
            lambda files: files.update(result=dict(selected=[dict(group=0, earlier=0, later=30)])),
        ):
            with self.subTest(change=change.__name__), self.assertRaises(ValueError):
                self.check(change)
        for name in ("source", "native", "manifest", "revisits", "settings", "graph"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.check(after=lambda home: (home / f"{name}.json").write_text("{}"))
            with self.subTest(missing=name), self.assertRaises(FileNotFoundError):
                self.check(after=lambda home: (home / f"{name}.json").unlink())


if __name__ == "__main__":
    unittest.main()
