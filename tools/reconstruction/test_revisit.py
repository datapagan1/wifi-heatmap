import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from tools.reconstruction import revisit, rgbd_chain, rgbd_export

SECOND = 1_000_000_000


class RevisitTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import cv2
            import numpy as np
        except ImportError:
            raise unittest.SkipTest("OpenCV or NumPy unavailable") from None
        cls.cv, cls.np = cv2, np

    def at(self, x):
        pose = self.np.eye(4)
        pose[0, 3] = x
        return pose

    def walk(self, end, seen, poses=None):
        """26 pictures: 3 m out and back, the chain ends at `end`, matches claim `seen`."""
        xs = [0.25 * min(i, 24 - i) for i in range(25)] + [0.0]
        poses = poses or [self.at(x + end * i / 25) for i, x in enumerate(xs)]
        info = dict(matches=60, inliers=50, weak_spread=0.1, reason=None)

        def match(i, j):
            # Pictures 0 and 1 are recognized in the last three.
            if i > 1 or j < 23:
                return None, dict(matches=0, inliers=0, reason="too_few_matches")
            return self.at(xs[j] + seen - xs[i]), info

        with mock.patch.object(revisit, "match", match):
            return revisit.recognize(list(range(26)), [(i + 1) * SECOND for i in range(26)], poses)

    def test_return_is_one_piece_of_evidence(self):
        result = self.walk(end=0.2, seen=0.0)
        accepted = [r for r in result["pairs"] if r["reason"] is None]
        self.assertEqual(len(accepted), 6)
        self.assertEqual(result["groups"], 1)
        self.assertTrue(all(r["later"] - r["earlier"] >= 20 for r in result["pairs"]))

    def test_equal_room_is_refused_although_neighbours_agree(self):
        result = self.walk(end=0.0, seen=4.0)
        reasons = {r["reason"] for r in result["pairs"] if "jump_m" in r}
        self.assertEqual(reasons, {"conflict_with_walk"})
        self.assertEqual(result["groups"], 0)

    def test_identical_furniture_in_one_room(self):
        # 6 m walked. Pictures cannot tell equal cupboards apart; only the walk can.
        self.assertEqual(self.walk(end=0.0, seen=0.75)["groups"], 0)
        self.assertEqual(self.walk(end=0.0, seen=0.45)["groups"], 1)

    def claims(self, poses, claimed, frames=None):
        """Matches exist only for the claimed pairs, each with 50 good points."""
        info = dict(matches=60, inliers=50, weak_spread=0.1, reason=None)

        def match(i, j):
            if (i, j) in claimed:
                return claimed[i, j], info
            return None, dict(matches=0, inliers=0, reason="too_few_matches")

        times = [(i + 1) * SECOND for i in range(len(poses))]
        with mock.patch.object(revisit, "match", match):
            rows = revisit.recognize(frames or list(range(len(poses))), times, poses)
        return rows["groups"], {(r["earlier"], r["later"]): r["reason"] for r in rows["pairs"]}

    def test_turn_on_the_spot_is_refused(self):
        poses = [self.at(0.0) for _ in range(27)]
        half_turn = self.np.diag([-1.0, 1, -1, 1])
        groups, reasons = self.claims(poses, {(0, 25): half_turn, (0, 26): half_turn})
        self.assertEqual(groups, 0)
        self.assertEqual(reasons[0, 25], "turn_conflicts_with_walk")

    def test_contradicting_matches_on_one_picture_refuse_each_other(self):
        poses = [self.at(0.25 * i) for i in range(31)]
        claimed = {(0, j): self.at(0.25 * j + (0.3 if j < 28 else -0.3)) for j in (25, 26, 29, 30)}
        groups, reasons = self.claims(poses, claimed)
        self.assertEqual(groups, 0)
        self.assertEqual({reasons[pair] for pair in claimed}, {"conflicting_matches"})

    def test_contradiction_through_a_picture_in_the_other_role(self):
        poses = [self.at(0.4 * i) for i in range(53)]
        claimed = {(0, j): self.at(0.4 * j + 0.9) for j in (25, 26)}
        claimed |= {(i, 51): self.at(0.4 * (51 - i) - 0.9) for i in (25, 26)}
        groups, reasons = self.claims(poses, claimed)
        self.assertEqual(groups, 0)
        self.assertEqual({reasons[pair] for pair in claimed}, {"conflicting_matches"})

    def test_missing_picture_keeps_its_place(self):
        poses = [self.at(0.0) for _ in range(27)]
        poses[25] = None
        frames = list(range(27))
        frames[25] = "key_missing_depth"
        # 24 and 26 are not neighbours just because 25 is missing.
        claimed = {(0, 24): self.at(0.0), (0, 26): self.at(0.0)}
        groups, reasons = self.claims(poses, claimed, frames)
        self.assertEqual(len(reasons), sum(range(1, 8)))
        self.assertEqual(reasons[0, 25], "key_missing_depth")
        self.assertEqual(reasons[0, 24], "no_neighbour_agrees")
        self.assertEqual(groups, 0)

    def test_nothing_is_matched_after_a_chain_break(self):
        poses = [self.at(0.0) if i < 24 else None for i in range(27)]
        _, reasons = self.claims(poses, {(0, 25): self.at(0.0), (0, 26): self.at(0.0)})
        self.assertEqual(
            {reason for (_, later), reason in reasons.items() if later >= 24}, {"no_chain_pose"}
        )

    def write_export(self, directory):
        """41 pictures, 3 of them key, the last without depth, in the format of rgbd_export."""
        rgb = [SECOND + i * 50_000_000 for i in range(41)]
        depth = rgb[:-1]
        native = rgbd_export.native_report(rgb, depth, lambda a, b: (self.at(-0.01), {}))
        keys = rgbd_chain.keyframe_chain(native, rgbd_chain.pairs(rgb, depth, keyframes=True))
        gray = self.cv.imencode(".png", self.np.zeros((480, 640), self.np.uint8))[1].tobytes()
        far = self.cv.imencode(".png", self.np.full((480, 640), 10000, self.np.uint16))[1]
        for kind, data in (("rgb", gray), ("depth", far.tobytes())):
            (directory / kind).mkdir()
            for row in native + keys:
                t = row[f"{kind}_ns"]
                name = None if t is None else f"{kind}/{t // SECOND}.{t % SECOND:09d}.png"
                row[f"{kind}_file"] = name
                row[f"{kind}_sha256"] = None
                if name:
                    # A trailing byte per time makes every picture unique.
                    (directory / name).write_bytes(data + str(t).encode())
                    row[f"{kind}_sha256"] = rgbd_export.digest(directory / name)
        (directory / "native.json").write_text(json.dumps(native))
        calibration, digest = rgbd_chain.calibration("freiburg1_room")
        return dict(
            sequence="freiburg1_room",
            calibration=calibration,
            calibration_sha256=digest,
            native_report_sha256=rgbd_export.digest(directory / "native.json"),
            keyframes=keys,
        )

    def test_export_is_checked_and_keeps_every_key_picture(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            manifest = self.write_export(directory)

            def read(change=lambda m: None):
                changed = json.loads(json.dumps(manifest))
                change(changed)
                (directory / "manifest.json").write_text(json.dumps(changed))
                digest = rgbd_export.digest(directory / "manifest.json")
                return revisit.read_export(directory, digest)

            frames, times, poses, source = read()
            self.assertEqual([isinstance(f, str) for f in frames], [False, False, True])
            self.assertEqual(times, [SECOND, 2 * SECOND, 3 * SECOND])
            self.assertAlmostEqual(poses[1][0][3], 0.2)
            self.assertIsNone(poses[2])
            self.assertEqual([p["rgb_ns"] for p in source["pictures"]], times)
            with self.assertRaises(ValueError):
                revisit.read_export(directory, "0" * 64)

            def moved(m):
                m["keyframes"][1]["camera_to_anchor"][0][3] += 0.1

            def outside(m):
                m["keyframes"][0]["rgb_file"] = "../secret.png"

            def swapped(m):
                first, second = m["keyframes"][:2]
                for key in ("rgb_file", "rgb_sha256"):
                    first[key] = second[key]

            changes = dict(
                truncated=lambda m: m["keyframes"].pop(),
                swapped_picture=swapped,
                moved_pose=moved,
                reordered=lambda m: m["keyframes"].reverse(),
                dropped_reason=lambda m: m["keyframes"][2].update(pose_refusal=None),
                path=outside,
                picture=lambda m: m["keyframes"][0].update(depth_sha256="0" * 64),
                lens=lambda m: m["calibration"].update(depth_unit_m=0.001),
                native=lambda m: m.update(native_report_sha256="0" * 64),
            )
            for name, change in changes.items():
                with self.subTest(name), self.assertRaises(ValueError):
                    read(change)

            native = json.loads((directory / "native.json").read_text())
            native[5]["source_to_destination"][0][3] = -0.5
            (directory / "native.json").write_text(json.dumps(native))
            digest = rgbd_export.digest(directory / "native.json")
            with self.assertRaises(ValueError):
                read(lambda m: m.update(native_report_sha256=digest))

    def test_measured_pose_with_lens_distortion(self):
        cv, np = self.cv, self.np
        k = np.array([[517.3, 0, 318.6], [0, 516.5, 255.3], [0, 0, 1]])
        lens = np.array([0.2624, -0.9531, -0.0054, 0.0026, 1.1633])
        noise = np.random.default_rng(2).integers(0, 256, (120, 160), dtype=np.uint8)
        wall = cv.resize(noise, (1600, 1200), interpolation=cv.INTER_CUBIC)

        def picture(shift):
            # A wall 2 m away, 2.5 mm per texel, seen through the real lens.
            v, u = np.mgrid[:480, :640].astype(np.float32)
            rays = cv.undistortPoints(np.dstack((u, v)).reshape(-1, 1, 2), k, lens)
            texel = (rays.reshape(480, 640, 2) * 2 + [shift, 0]) / 0.0025 + [800, 600]
            gray = cv.remap(wall, texel.astype(np.float32), None, cv.INTER_LINEAR)
            return revisit.frame(gray, np.full((480, 640), 2.0), k, lens)

        pose, info = revisit.match(picture(0.0), picture(0.1))
        self.assertIsNone(info["reason"])
        np.testing.assert_allclose(pose, self.at(0.1), atol=0.005)


if __name__ == "__main__":
    unittest.main()
