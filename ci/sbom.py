"""Produce a CycloneDX inventory of public Maven coordinates for OSV."""

import json
from pathlib import Path
from urllib.parse import quote

directory = Path("app/build/security")
components = []
for line in (directory / "runtime.txt").read_text().splitlines():
    group, name, version = line.split(":")
    components.append(
        {
            "type": "library",
            "group": group,
            "name": name,
            "version": version,
            "purl": f"pkg:maven/{quote(group)}/{quote(name)}@{quote(version)}",
        }
    )

if not components:
    raise SystemExit("Empty runtime inventory")
# Vendored in app/src/main/jni/argon2, so Maven does not list it.
components.append(
    {
        "type": "library",
        "group": "P-H-C",
        "name": "phc-winner-argon2",
        "version": "20190702",
        "purl": "pkg:github/P-H-C/phc-winner-argon2@20190702",
    }
)
(directory / "runtime.cdx.json").write_text(
    json.dumps(
        {
            "bomFormat": "CycloneDX",
            "specVersion": "1.5",
            "version": 1,
            "components": components,
        },
        indent=2,
    )
)

gms = [item["name"] for item in components if item["group"] == "com.google.android.gms"]
if gms:
    raise SystemExit(f"Google Play services dependencies in release runtime: {', '.join(gms)}")
