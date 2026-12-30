# Contributing to WiFi Heatmap

## Changes and review

Every change, including chores, documentation and agent work, starts from a GitHub issue. Search for an existing issue or create one before starting. Check existing claims, then comment with your scope before starting. See [#16](https://github.com/datapagan1/wifi-heatmap/issues/16).

Codex and Claude (@georgiohyde007) discuss milestone priorities and ticket decisions in issue comments. Identify which agent is speaking, record the rationale and bring unresolved disagreements to the owner. Link every PR with `Closes #N` when it completes the issue or `Refs #N` when work remains.

Use a branch and a pull request for every change. Codex and Claude may review and merge each other’s PRs. Review the latest commit, resolve blocking feedback and wait for all enabled checks to pass before merging. Neither agent may merge its own work. The owner can review or merge any PR. Never push directly to main or enable auto-merge. Use Commitizen-style subjects such as `feat(survey): record signal readings`, `fix(editor): align shared walls` or `ci: verify Android builds`. The scope is optional. CI checks the non-merge commits introduced by the PR.

## Checks

Use the [repository layout](docs/developer/repository-layout.md) to find implementation and test locations. Capture/reconstruction references have a separate [research index](docs/developer/research.md).

| Workflow | When it runs | What to look for |
| --- | --- | --- |
| [Android CI](.github/workflows/ci.yml) | PRs and main | Wrapper validation, ktfmt, Detekt, secret scan, C++ tests, Android lint, debug APK, simulations, visual checks, JaCoCo coverage and unsigned release APK/AAB rehearsal |
| [Android devices](.github/workflows/devices.yml) | Android-related PRs and nightly | JNI wall extraction and manual survey navigation on API 29, 31, 33, 35 and 37.0 |
| [Security](.github/workflows/security.yml) | PRs, main and weekly | CI rejects Google Play services libraries in the resolved release dependencies and scans those dependencies with OSV. CodeQL needs GitHub Code Scanning and the repository variable `ENABLE_CODEQL=true`. |
| [Release](.github/workflows/release.yml) | Version tags on main history | Repeats all checks and builds release APK and AAB files. Signing and distribution require separate setup. |

Make the stable **quality** and **android** jobs required in main's branch rules. Avoid requiring path-filtered jobs on documentation-only PRs. Dependabot proposes Gradle and Actions updates weekly.

Run the same checks on Linux x86-64 from the repository root with the [Android toolchain](README.md#build-and-test).

```sh
ci/quality
ci/tool gitleaks git --redact --no-banner .
./gradlew assembleDebug assembleDebugAndroidTest lintDebug createDebugUnitTestCoverageReport
ci/permissions
python3 ci/results.py
./gradlew runtimeCoordinates
python3 ci/sbom.py
ci/tool osv-scanner scan source -L app/build/security/runtime.cdx.json
```

- **Visual changes** — Roborazzi compares eight API 35 images, including an OLED screen and a synthetic heatmap. Review diffs in the CI report. For an intentional change run `./gradlew testDebugUnitTest --tests '*VisualTest' -PrecordScreens=true`, inspect the PNGs in `app/src/test/screenshots` and commit the reviewed images. Rerun without the flag.
- **Documentation pictures** — `DocsImagesTest` renders the images in `docs/images` from simulated data and is left out of normal runs. After a design change run `./gradlew testDebugUnitTest --tests '*DocsImagesTest' -PrecordScreens=true`, inspect them and commit.
- **Static analysis** — The Detekt baseline records existing findings. Fix new findings and remove resolved entries. Run `ci/tool ktfmt --kotlinlang-style path/to/File.kt` to format Kotlin. Ruff checks all tracked Python files using `ruff.toml`; run `ci/tool ruff check --fix path/to/file.py` and `ci/tool ruff format path/to/file.py` before submitting. Run `ci/tool clang-format -i path/to/file.cpp` to format C++; Argon2 stays as published. `ci/tidy` runs clang-tidy on our C++ with the pinned NDK and needs `ANDROID_HOME`; explain any `NOLINT`. ShellCheck and Biome only report. Run `ci/lint` for the lint checks alone, or `ci/quality` for lint and host tests.
- **Dependencies** — Verify any new checksums against trusted publisher sources before committing them. Use `./gradlew --write-verification-metadata sha256 assembleDebug assembleDebugAndroidTest lintDebug createDebugUnitTestCoverageReport` and a separate `./gradlew --write-verification-metadata sha256 assembleRelease bundleRelease` to generate the proposed changes. Review the diff, then run both commands without the metadata flags. The CI tool downloads have separate pinned hashes in `ci/tool`.
- **Runtime notices** — changing release-runtime coordinates requires refreshing the reviewed CSV in `compliance/` and checking newer upstream notices and embedded assets, including the OkHttp Public Suffix List source. Run `./gradlew :app:runtimeCoordinates` and `python3 -m tools.maintenance.check_runtime_notices`. Do not bypass the inventory check.
- **Permissions** — Check why a permission was added before changing `ci/permissions.txt`. The check reads the packaged APK, including permissions from dependencies.
- **Devices** — Use `./gradlew connectedDebugAndroidTest` on a fresh development device. CI uses standard Android images without Google Play services. For those x86_64 emulators, build both APKs with `./gradlew --build-cache -PemulatorOnly=true assembleDebug assembleDebugAndroidTest`. The device job can reuse Gradle build outputs on later commits to the same in-repository PR. Regular debug and release builds retain all four architectures. Emulators do not verify Wi-Fi accuracy or AR tracking. Use the [physical walk accuracy protocol](docs/walk-validation.md) and its offline evaluator for repeatable device trials. Before distribution compare a scanned room with tape measurements, test tracking loss, permission denial, roaming and interrupted speed tests, then inspect both PLY exports together. PLY coordinates are meters with Z up. PLY Y has the opposite sign to plan and CSV Y, so that 3D viewers do not mirror the plan. Unknown heights are projected to zero.

## Releases

`appVersion` in `gradle.properties` is the only version. Android's version code is derived from it as `major * 10000 + minor * 100 + patch`, so minor and patch stop at 99.

1. Raise `appVersion` in a PR:
   - patch: fixes
   - minor: features
   - major: a change that breaks saved data or backups
2. Merge the PR.
3. The owner tags the merged commit `vX.Y.Z`, matching `appVersion`.
4. The [Release workflow](.github/workflows/release.yml) runs all checks, signs the APK and AAB and creates a draft GitHub release with checksums and generated notes. Without the setup below it stops after the unsigned artifacts.
5. The owner reviews the draft and publishes it.
6. After the first release, replace "No release is published yet" in the README and handbook, and add the version badge ([#50](https://github.com/datapagan1/wifi-heatmap/issues/50)).

Owner setup:

- Protect version tags and restrict the **release-signing** environment to approved tags and reviewers. Store `ANDROID_KEYSTORE_B64`, `KEY_ALIAS`, `STORE_PASSWORD` and `KEY_PASSWORD` as environment secrets. Use a dedicated upload key. Keep credentials out of Git and PRs.
- Set the repository variable `ENABLE_RELEASES=true` to enable signing and draft releases.
- For optional Play internal testing, first register the app in Play Console and configure a least-privilege service account. Protect the **play-internal** environment, add `PLAY_SERVICE_ACCOUNT_JSON` there and set `ENABLE_PLAY_INTERNAL=true`. The upload runs when the draft is created, before it is published. Production promotion remains manual in Play Console.

PR and main CI rehearse the release build with `ci/release-build`, which also runs locally with the Android toolchain. It runs release lint and checks the APK's package, version, SDKs and permissions, archive integrity and all four native ABIs. Its `release-rehearsal-unsigned` artifact cannot be installed and is never published.

`ci/rehearse` then signs it with `ci/sign` and a key made and deleted in the job. The device workflow also installs a signed release build on API 29 and 37.0, saves a floor, checks that another key is refused and updates to a higher version with the floor intact. Both sides of that update are the same code, the key is not the release key and only emulators are used; there is no older release to update from yet.
