import tempfile
import unittest
from pathlib import Path

from .check_runtime_notices import check_inventory


class RuntimeNoticeInventoryTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        root = Path(self.temp.name)
        self.runtime = root / "runtime.txt"
        self.inventory = root / "inventory.csv"
        self.header = "group,artifact,version,declared_license,pom_source\n"
        self.row = 'g,a,1,"Apache 2.0 (https://www.apache.org/licenses/LICENSE-2.0.txt)",https://example.test/a.pom\n'

    def test_exact_coordinates(self):
        self.runtime.write_text("g:a:1")
        self.inventory.write_text(self.header + self.row)
        check_inventory(self.runtime, self.inventory)

    def test_changed_version_fails(self):
        self.runtime.write_text("g:a:2")
        self.inventory.write_text(self.header + self.row)
        with self.assertRaisesRegex(ValueError, "Missing:.*g:a:2"):
            check_inventory(self.runtime, self.inventory)

    def test_duplicate_and_unknown_license_fail(self):
        self.runtime.write_text("g:a:1")
        self.inventory.write_text(self.header + self.row + self.row)
        with self.assertRaisesRegex(ValueError, "duplicate"):
            check_inventory(self.runtime, self.inventory)
        self.inventory.write_text(self.header + "g,a,1,Unknown,https://example.test/a.pom\n")
        with self.assertRaisesRegex(ValueError, "Unreviewed license"):
            check_inventory(self.runtime, self.inventory)
