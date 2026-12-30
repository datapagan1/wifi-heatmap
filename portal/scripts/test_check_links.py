"""Regression cases for link validation across a nested deployment."""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

CHECKER = Path(__file__).with_name("check-links.py")


class CheckLinksTest(unittest.TestCase):
    def check(self, html, base="/wifi-heatmap/next", reference=True):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            (root / "index.html").write_text(html, encoding="utf-8")
            (root / "guide").mkdir()
            (root / "guide/index.html").write_text('<h1 id="intro">Guide</h1>', encoding="utf-8")
            if reference:
                (root / "reference").mkdir()
                (root / "reference/index.html").write_text("<h1>Reference</h1>", encoding="utf-8")
            return subprocess.run(
                [sys.executable, str(CHECKER), str(root), "--base", base],
                capture_output=True,
                text=True,
                check=False,
            )

    def test_links_and_anchor_with_nested_base(self):
        result = self.check('<a href="/wifi-heatmap/next/guide/#intro">Guide</a>')
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_missing_anchor(self):
        result = self.check('<a href="guide/#absent">Guide</a>')
        self.assertNotEqual(0, result.returncode)
        self.assertIn("missing fragment", result.stdout)

    def test_link_must_stay_inside_version(self):
        result = self.check('<a href="/guide/">Escape</a>')
        self.assertNotEqual(0, result.returncode)
        self.assertIn("escapes configured base", result.stdout)

    def test_remote_resource_rejected_but_external_links_allowed(self):
        result = self.check('<a href="https://github.com/">Source</a>')
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        result = self.check('<img src="https://example.com/image.png">')
        self.assertNotEqual(0, result.returncode)
        self.assertIn("third-party asset", result.stdout)

    def test_generated_reference_required_in_ci(self):
        result = self.check("<p>Handbook</p>", reference=False)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("No generated Kotlin reference", result.stderr)


if __name__ == "__main__":
    unittest.main()
