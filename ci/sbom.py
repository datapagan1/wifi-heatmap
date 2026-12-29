"""Produce a CycloneDX inventory of public Maven coordinates for OSV."""
import json
from pathlib import Path
from urllib.parse import quote

directory = Path("app/build/security")
components = []
for line in (directory / "runtime.txt").read_text().splitlines():
    group, name, version = line.split(":")
    components.append({
        "type": "library", "group": group, "name": name, "version": version,
        "purl": f"pkg:maven/{quote(group)}/{quote(name)}@{quote(version)}",
    })

if not components:
    raise SystemExit("Empty runtime inventory")
(directory / "runtime.cdx.json").write_text(json.dumps({
    "bomFormat": "CycloneDX", "specVersion": "1.5", "version": 1,
    "components": components,
}, indent=2))
