# Repository layout

The source, research tools, CI and documentation live together so changes can
be reviewed against the same revision. The Android app is one Gradle module, and
`trial/` is a small separate test app that is never released;
the local research utilities are not part of its APK.

| Path | Responsibility |
| --- | --- |
| `app/` | Android application, Compose UI, survey and mapping implementation, tests and resources |
| `app/src/main/java/dev/datapagan/heatmap/` | Kotlin production code; `capture/` records multimedia, owns wire formats and contains recording controls, listing and export UI, `network/` handles connectivity, `viewer/` owns the 3D viewer, `plan/` contains the 2D plan canvas and editing geometry, `overlay/` handles AR signal rendering, `tracking/` handles tracking diagnostics, `walk/` owns AR walk UI, lifecycle, mapping transforms and provisional wall gaps (serialized WalkDraft and JNI-bound DepthWalls remain root), `evidence/` handles wall evidence, `reconstruction/` holds engines that turn a finished recording into a candidate plan (no screen uses them yet), `rendering/` owns interpolation, shared raster, plan image import and PNG output, `backup/` contains backup controller/UI/passphrase handling; the existing serialized format and JNI-bound encryption stay in the root package, and `settings/` contains settings UI, privacy notices and local bug-report helpers |
| `app/src/main/jni/` | Native geometry and encryption code, including pinned Argon2 sources |
| `app/src/test/`, `app/src/androidTest/` | Local, native, visual and device regressions |
| `trial/` | Separate test app for phone experiments: depth network, Gaussian splat, two lenses and taped depth; `trial/README.md` explains it |
| `tools/maintenance/` | Refresh official device support and check reviewed runtime notices |
| `tools/validation/` | Build synthetic backup trials and evaluate walk accuracy or device performance |
| `tools/capture/` | Capture reader, source fingerprints, depth/IMU/RGB/video replay and exports |
| `tools/reconstruction/` | Experimental geometry, pose and result-package engines |
| `tools/evaluation/` | Synthetic/public dataset adapters, fixtures, pose and geometry metrics |
| `tools/fixtures/` | Small, reproducible synthetic inputs used by the host tests |
| `ci/`, `.github/` | Reusable quality/build scripts, CI workflows and repository automation |
| `compliance/` | Reviewed runtime license inventory and bundled notices |
| `docs/` | Canonical user, developer, validation and research Markdown, diagrams and assets |
| `portal/` | Starlight source, build scripts and generated-portal configuration |
| `gradle/` and root Gradle files | Wrapper, dependency versions and verification metadata |

## Where to add work

- App behavior and its tests belong under `app/`. Keep feature code with its
  related domain rather than introducing a new general-purpose utility for each
  feature. Put focused JVM tests in the matching domain under
  `app/src/test/java/dev/datapagan/heatmap/`; shared fixtures, format/native
  regressions and cross-feature UI tests may remain at the package root.
- Host maintenance and physical validation commands belong in their named tool
  directory, with adjacent tests. Capture reads and fingerprints immutable inputs; reconstruction produces candidate outputs; evaluation creates fixtures and scores outputs. Place new commands and adjacent tests in the relevant package. Invoke host commands from the repository root with `python3 -m tools.<domain>.<module>` (not a custom import path).
- App-facing and developer-facing instructions belong in the canonical
  [handbook](../index.md). [Capture and reconstruction research](research.md)
  has a separate index to distinguish experimental algorithms from app features.
  Do not maintain a second copy of the handbook in the portal.
- Keep generated build products, downloaded model weights, captures and research
  outputs out of Git. Only deliberately reviewed synthetic test fixtures and
  checked-in reproducibility metadata belong in the repository.

Run all host tool tests from the checkout root:

```sh
python3 -m unittest discover -s tools -t .
ci/quality
```

See the [contribution workflow](index.md) and [testing and release guide](testing-release.md)
for test scope, pinned dependencies and device verification. Moving files does
not change app identity, recording formats or supported device claims.
