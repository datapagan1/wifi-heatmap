import json
import shutil
import tempfile
import unittest
from pathlib import Path

from tools.reconstruction.artifact import create_manifest, safe_artifact_path, verify_manifest


class ArtifactTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.source = self.root / "capture"
        shutil.copytree(Path(__file__).parents[1] / "fixtures" / "capture-v1", self.source)
        self.package = self.root / "result"
        self.package.mkdir()
        (self.package / "surface.ply").write_text("ply\nformat ascii 1.0\n")
        (self.package / "plan.json").write_text(
            json.dumps(dict(walls_xz_m=[[[0, 0], [1, 1]]], doors_xz_m=[]))
        )
        self.specs = [("surface_points", "surface.ply"), ("wall_proposals", "plan.json")]

    def create(self, specs=None, segment=0, inputs=None, basis="recorded"):
        specs = self.specs if specs is None else specs
        specs = (
            [dict(kind=k, path=p, evidence="measured", models=[]) for k, p in specs]
            if all(isinstance(s, tuple) for s in specs)
            else specs
        )
        return create_manifest(
            self.source,
            self.package,
            segment,
            inputs or ["raw_depth"],
            "tsdf",
            "ref-1",
            {"voxel_m": 0.1},
            "partial",
            basis,
            specs,
        )

    def test_roundtrip_candidate_and_source_immutable(self):
        before = {p.name: p.read_bytes() for p in self.source.iterdir()}
        self.assertEqual(self.create(), verify_manifest(self.source, self.package))
        manifest = json.loads((self.package / "reconstruction.json").read_text())
        self.assertEqual(manifest["source"]["declared_inputs"], ["poses", "raw_depth"])
        self.assertGreater(manifest["source"]["segment_observations"]["poses"], 0)
        self.assertEqual(manifest["artifacts"][1]["role"], "derived_plan_candidate")
        self.assertTrue(manifest["result"]["candidate_only"])
        self.assertEqual(before, {p.name: p.read_bytes() for p in self.source.iterdir()})
        with self.assertRaises(FileExistsError):
            self.create()

    def test_source_and_artifact_tampering(self):
        self.create()
        p = self.package / "surface.ply"
        original = p.read_bytes()
        p.write_bytes(original + b"edited")
        with self.assertRaisesRegex(ValueError, "content"):
            verify_manifest(self.source, self.package)
        p.write_bytes(original)
        depth = self.source / "depth.bin"
        data = depth.read_bytes()
        depth.write_bytes(bytes([data[0] ^ 1]) + data[1:])
        with self.assertRaisesRegex(ValueError, "identity"):
            verify_manifest(self.source, self.package)

    def test_reject_wrong_segment_and_unavailable_source(self):
        with self.assertRaisesRegex(ValueError, "segment"):
            self.create(segment=99)
        with self.assertRaisesRegex(ValueError, "declared input"):
            self.create(inputs=["smoothed_depth"])
        self.assertFalse((self.package / "reconstruction.json").exists())

    def test_reject_extra_file_duplicate_and_traversal(self):
        with self.assertRaisesRegex(ValueError, "duplicate"):
            self.create(specs=[("surface_points", "surface.ply"), ("surface_points", "plan.json")])
        with self.assertRaisesRegex(ValueError, "Unsafe"):
            self.create(specs=[("surface_points", "../capture/depth.bin")])
        extra = self.package / "unlisted.txt"
        extra.write_text("not declared")
        with self.assertRaisesRegex(ValueError, "Undeclared"):
            self.create()
        extra.unlink()
        (self.package / "link").symlink_to(self.source / "depth.bin")
        with self.assertRaisesRegex(ValueError, "symbolic"):
            self.create(specs=[("surface_points", "link"), ("wall_proposals", "plan.json")])
        self.assertFalse((self.package / "reconstruction.json").exists())

    def test_path_metadata_bounds_match_android(self):
        for name in (
            "a/" * 64 + "plan.json",
            "x" * 4097,
            "é" * 2049,
            "name\x1f.json",
            "name\x85.json",
        ):
            self.assertFalse(safe_artifact_path(name))
            with self.assertRaisesRegex(ValueError, "Unsafe"):
                self.create(specs=[("wall_proposals", name)])
        self.assertTrue(safe_artifact_path("a/" * 63 + "plan.json"))
        self.assertTrue(safe_artifact_path("é" * 2048))
        self.assertTrue(safe_artifact_path("plans/plan.json"))

    def test_refined_requires_pose_solution_and_visual_is_not_plan(self):
        with self.assertRaisesRegex(ValueError, "pose solution"):
            self.create(basis="refined")
        (self.package / "surface.ply").unlink()
        (self.package / "plan.json").unlink()
        (self.package / "visual.ply").write_text("not a plan")
        self.create(specs=[("gaussian_splat", "visual.ply")])
        manifest = json.loads((self.package / "reconstruction.json").read_text())
        self.assertEqual(manifest["artifacts"][0]["role"], "appearance_only")
        manifest["result"]["candidate_only"] = False
        (self.package / "reconstruction.json").write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, "metadata"):
            verify_manifest(self.source, self.package)

    def test_learned_evidence_requires_model_and_hash(self):
        specs = [
            dict(kind="surface_points", path="surface.ply", evidence="learned_assisted", models=[]),
            dict(kind="wall_proposals", path="plan.json", evidence="measured", models=[]),
        ]
        with self.assertRaisesRegex(ValueError, "model provenance"):
            self.create(specs=specs)
        specs[0]["models"] = [dict(name="example", weights_sha256="bad")]
        with self.assertRaisesRegex(ValueError, "model provenance"):
            self.create(specs=specs)
        specs[0]["models"][0]["weights_sha256"] = "a" * 64
        self.create(specs=specs)
        self.assertEqual(verify_manifest(self.source, self.package)["artifacts"], 2)
        manifest = json.loads((self.package / "reconstruction.json").read_text())
        self.assertEqual(manifest["artifacts"][0]["evidence"], "learned_assisted")
        manifest["artifacts"][0]["models"] = []
        (self.package / "reconstruction.json").write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, "model provenance"):
            verify_manifest(self.source, self.package)

    def test_partial_source_and_invalid_plan(self):
        (self.source / "complete.json").unlink()
        self.create()
        manifest = json.loads((self.package / "reconstruction.json").read_text())
        self.assertFalse(manifest["source"]["capture_complete"])
        (self.package / "reconstruction.json").unlink()
        (self.package / "plan.json").write_text(
            json.dumps(dict(walls_xz_m=[[[1, 1], [1, 1]]], doors_xz_m=[]))
        )
        with self.assertRaisesRegex(ValueError, "Zero-length"):
            self.create()
        self.assertFalse((self.package / "reconstruction.json").exists())


if __name__ == "__main__":
    unittest.main()
