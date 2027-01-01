import unittest

from tools.reconstruction.rgbd_chain import (
    calibration,
    compose_chain,
    keyframe_chain,
    pairs,
)


class PairingTest(unittest.TestCase):
    def test_exact_tie_duplicate_no_second_choice(self):
        rgb = [100_000_000, 110_000_000, 150_000_000, 200_000_000]
        depth = [90_000_000, 140_000_000, 180_000_000]
        rows = pairs(rgb, depth)
        self.assertEqual(
            [r["status"] for r in rows],
            [
                "paired",
                "duplicate_depth",
                "paired",
                "paired",
            ],
        )
        self.assertEqual(
            [r["depth_ns"] for r in rows], [90_000_000, None, 140_000_000, 180_000_000]
        )
        # Exact midpoint picks earlier, even when a later choice is available.
        self.assertEqual(pairs([100_000_000], [90_000_000, 110_000_000])[0]["depth_ns"], 90_000_000)

    def test_fixed_target_not_restarted_after_miss(self):
        rgb = [100_000_000, 1_121_000_000, 2_119_000_000, 2_200_000_000]
        rows = pairs(rgb, rgb, keyframes=True)
        self.assertEqual(
            [r["target_ns"] for r in rows], [100_000_000, 1_100_000_000, 2_100_000_000]
        )
        self.assertEqual([r["rgb_ns"] for r in rows], [100_000_000, None, 2_119_000_000])
        self.assertEqual(rows[1]["status"], "missing_rgb")

    def test_bad_timestamps(self):
        for invalid in ([], [0], [1, 1], [2, 1], [True], [1.0], [2**63]):
            with self.assertRaises(ValueError):
                pairs(invalid, [1])

    def test_publisher_calibration(self):
        fr1, digest = calibration("freiburg1_room")
        fr3, other = calibration("freiburg3_long_office_household")
        self.assertEqual(calibration("freiburg1_room")[1], digest)
        self.assertNotEqual(digest, other)
        self.assertEqual(fr1["intrinsics_fx_fy_cx_cy"], [517.3, 516.5, 318.6, 255.3])
        self.assertEqual(fr1["depth_unit_m"], 1 / 5000)
        self.assertEqual(fr3["distortion_k1_k2_p1_p2_k3"], [0.0] * 5)
        self.assertEqual(digest, "5506f63b9ab7a3645fcbf79b2ac7cd63753b16893ea01657fc0a1e02589f47c6")
        self.assertEqual(other, "2dd8b93864b7d8fd2f7d62569961d06a9032ad2a2aad198b4a31033e6d6594e6")
        for sequence in (
            "freiburg3_nostructure_texture_near_withloop",
            "freiburg3_nostructure_notexture_near_withloop",
        ):
            candidate, candidate_digest = calibration(sequence)
            self.assertEqual(candidate, fr3 | {"sequence": sequence})
            self.assertNotEqual(candidate_digest, other)
        with self.assertRaises(ValueError):
            calibration("unexpected")


class ChainTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            import numpy as np
        except ImportError:
            raise unittest.SkipTest("NumPy unavailable") from None
        cls.np = np

    def test_composition_skipped_inputs_and_permanent_break(self):
        np = self.np
        rgb = [100, 130, 160, 190, 220, 250]
        rows = pairs(
            [t * 1_000_000 for t in rgb], [t * 1_000_000 for t in [100, 160, 190, 220, 250]]
        )
        called = []

        def estimate(a, b):
            called.append((a["rgb_ns"], b["rgb_ns"]))
            if b["rgb_ns"] == 190_000_000:
                return None
            transform = np.eye(4)
            transform[0, 3] = 0.1
            return transform

        result = compose_chain(rows, estimate)
        self.assertEqual(
            [r["factor"] for r in result],
            [
                "anchor",
                "skipped_input",
                "accepted",
                "failed",
                "accepted",
                "accepted",
            ],
        )
        self.assertEqual(len(called), 4)
        self.assertEqual(called[0], (100_000_000, 160_000_000))
        self.assertAlmostEqual(result[2]["camera_to_anchor"][0][3], -0.1)
        self.assertTrue(all(r["camera_to_anchor"] is None for r in result[3:]))
        self.assertEqual(result[-1]["segment"], 1)

    def test_gap_and_native_counters(self):
        np = self.np
        rgb = [100_000_000 + i * 100_000_000 for i in range(11)] + [1_201_000_000, 2_100_000_000]
        native = pairs(rgb, rgb)
        result = compose_chain(native, lambda a, b: np.eye(4))
        keys = keyframe_chain(result, pairs(rgb, rgb, keyframes=True))
        self.assertEqual(keys[0]["native_factors"]["anchor"], 1)
        self.assertEqual(keys[1]["native_factors"]["attempted"], 10)
        self.assertEqual(keys[1]["native_factors"]["gap"], 0)
        self.assertEqual(keys[2]["native_factors"]["gap"], 2)
        self.assertIsNone(keys[2]["camera_to_anchor"])
        self.assertEqual(keys[2]["pose_refusal"], "unanchored_chain")
        self.assertEqual(keys[2]["native_factor"], "gap")
        self.assertEqual(keys[2]["native_status"], "paired")
        self.assertIsNone(keys[1]["pose_refusal"])

    def test_noncommuting_motion_and_missing_key_pose(self):
        np = self.np
        a = np.eye(4)
        a[:2, :2] = [[0, -1], [1, 0]]
        b = np.eye(4)
        b[0, 3] = 0.1
        rows = pairs(
            [100_000_000, 150_000_000, 200_000_000], [100_000_000, 150_000_000, 200_000_000]
        )
        estimates = iter([a, b])
        result = compose_chain(rows, lambda previous, current: next(estimates))
        np.testing.assert_allclose(result[-1]["camera_to_anchor"], np.linalg.inv(b @ a))
        key = keyframe_chain(
            result,
            [
                dict(
                    target_ns=100_000_000, rgb_ns=100_000_000, depth_ns=100_000_000, status="paired"
                ),
                dict(
                    target_ns=200_000_000, rgb_ns=200_000_000, depth_ns=None, status="missing_depth"
                ),
            ],
        )
        self.assertIsNone(key[1]["camera_to_anchor"])
        self.assertEqual(key[1]["pose_refusal"], "key_missing_depth")
        self.assertEqual(key[1]["native_factor"], "accepted")
        self.assertEqual(key[1]["native_factors"]["attempted"], 2)

    def test_keyframe_paired_but_native_depth_already_used(self):
        # The 1 Hz target at 1.1s independently pairs depth 1.09s.
        # Native RGB at 1.08s has already used it. No motion failure or gap.
        rgb = [100_000_000 + i * 50_000_000 for i in range(41)]
        rgb.insert(20, 1_080_000_000)
        depth = [t if t != 1_100_000_000 else 1_090_000_000 for t in rgb if t != 1_080_000_000]
        result = compose_chain(pairs(rgb, depth), lambda a, b: self.np.eye(4))
        keys = keyframe_chain(result, pairs(rgb, depth, keyframes=True))
        self.assertEqual(keys[1]["status"], "paired")
        self.assertEqual(keys[1]["native_status"], "duplicate_depth")
        self.assertEqual(keys[1]["native_factor"], "skipped_input")
        self.assertEqual(keys[1]["pose_refusal"], "native_duplicate_depth")
        self.assertIsNone(keys[1]["segment"])
        self.assertIsNone(keys[1]["camera_to_anchor"])
        self.assertEqual(keys[1]["native_factors"]["failed"], 0)
        self.assertEqual(keys[1]["native_factors"]["gap"], 0)
        self.assertIsNotNone(keys[2]["camera_to_anchor"])
        self.assertIsNone(keys[2]["pose_refusal"])

    def test_initial_unpaired_frame_does_not_shift_anchor(self):
        rows = pairs([100_000_000, 150_000_000, 200_000_000], [150_000_000, 200_000_000])
        result = compose_chain(rows, lambda a, b: self.np.eye(4))
        self.assertEqual(
            [r["factor"] for r in result], ["skipped_input", "missing_anchor", "accepted"]
        )
        self.assertTrue(all(r["camera_to_anchor"] is None for r in result))

    def test_invalid_rigid_transform_is_not_a_refusal(self):
        with self.assertRaises(ValueError):
            compose_chain(pairs([1, 2], [1, 2]), lambda a, b: self.np.zeros((4, 4)))
