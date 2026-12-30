# Repository layout

The source, research tools, CI and documentation live together so changes can
be reviewed against the same revision. The Android app is one Gradle module;
the local research utilities are not part of its APK.

| Path | Responsibility |
| --- | --- |
| `app/` | Android application, Compose UI, survey and mapping implementation, tests and resources |
| `app/src/main/java/dev/datapagan/heatmap/` | Kotlin production code; `capture/` owns multimedia recording and its wire-format contracts |
| `app/src/main/jni/` | Native geometry and encryption code, including pinned Argon2 sources |
| `app/src/test/`, `app/src/androidTest/` | Local, native, visual and device regressions |
| `tools/maintenance/` | Refresh official device support and check reviewed runtime notices |
| `tools/validation/` | Build synthetic backup trials and evaluate walk accuracy or device performance |
| `tools/` | Existing research/replay/geometry tools and adjacent tests; domain migration in progress |
| `tools/fixtures/` | Small, reproducible synthetic inputs used by the host tests |
| `ci/`, `.github/` | Reusable quality/build scripts, CI workflows and repository automation |
| `compliance/` | Reviewed runtime license inventory and bundled notices |
| `docs/` | Canonical user, developer, validation and research Markdown, diagrams and assets |
| `portal/` | Starlight source, build scripts and generated-portal configuration |
| `gradle/` and root Gradle files | Wrapper, dependency versions and verification metadata |

## Where to add work

- App behavior and its tests belong under `app/`. Keep feature code with its
  related domain rather than introducing a new general-purpose utility for each
  feature.
- Host maintenance and physical validation commands belong in their named tool
  directory, with adjacent tests. The research utilities are being organized
  incrementally under [the repository migration issue](https://github.com/datapagan1/wifi-heatmap/issues/249);
  follow its current ownership and path decisions before moving capture or
  reconstruction code.
- App-facing and developer-facing instructions belong in the canonical
  [handbook](../index.md). [Capture and reconstruction research](research.md)
  has a separate index to distinguish experimental algorithms from app features.
  Do not maintain a second copy of the handbook in the portal.
- Keep generated build products, downloaded model weights, captures and research
  outputs out of Git. Only deliberately reviewed synthetic test fixtures and
  checked-in reproducibility metadata belong in the repository.

Run all host tool tests from the checkout root:

```sh
python3 -m unittest discover -s tools
ci/quality
```

See the [contribution workflow](index.md) and [testing and release guide](testing-release.md)
for test scope, pinned dependencies and device verification. Moving files does
not change app identity, recording formats or supported device claims.
