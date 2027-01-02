"""Refuse release-runtime inventory drift until declarations have been reviewed."""

import csv
from pathlib import Path


def check_inventory(runtime: Path, inventory: Path):
    with inventory.open(newline="") as stream:
        rows = list(csv.DictReader(stream))
    actual = runtime.read_text().splitlines()
    declared = [":".join(row[key] for key in ("group", "artifact", "version")) for row in rows]
    if not actual or not declared or len(declared) != len(set(declared)):
        raise ValueError("Empty or duplicate runtime notice inventory")
    for row in rows:
        license_text = row["declared_license"]
        if not any(
            token in license_text
            for token in (
                "apache.org/licenses/LICENSE-2.0",
                "BSD-3-Clause",
                "opensource.org/licenses/MIT",
                "ARCore Additional Terms",
            )
        ):
            raise ValueError(f"Unreviewed license: {row['group']}:{row['artifact']}")
    missing = sorted(set(actual) - set(declared))
    stale = sorted(set(declared) - set(actual))
    if missing or stale:
        raise ValueError(
            f"Runtime notice inventory drift; review publisher declarations.\n"
            f"Missing: {missing}\nStale: {stale}"
        )


if __name__ == "__main__":
    inventories = list(Path("compliance").glob("runtime-licenses-*.csv"))
    if len(inventories) != 1:
        raise SystemExit("Expected one reviewed runtime license inventory")
    try:
        check_inventory(Path("app/build/security/runtime.txt"), inventories[0])
        if Path("LICENSE").read_bytes() != Path("compliance/notices/LGPL-2.1.txt").read_bytes():
            raise ValueError("Packaged app license differs from the repository LICENSE")
        if (
            Path("app/src/main/jni/argon2/LICENSE").read_bytes()
            != Path("compliance/notices/Argon2-LICENSE.txt").read_bytes()
        ):
            raise ValueError("Packaged Argon2 license differs from the vendored one")
    except ValueError as error:
        raise SystemExit(str(error)) from error
    print("Runtime license inventory matches resolved coordinates.")
