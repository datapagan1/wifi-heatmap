# Tests, CI and release workflow

The authoritative build and review instructions are [CONTRIBUTING.md](https://github.com/datapagan1/wifi-heatmap/blob/main/CONTRIBUTING.md) and the [workflow definitions](https://github.com/datapagan1/wifi-heatmap/tree/main/.github/workflows). Use the same pinned toolchain and checks locally where possible.

## Verification layers

| Check | What it establishes |
| --- | --- |
| ci/quality | Workflow syntax, Kotlin formatting, Detekt, native wall geometry with undefined-behavior checks, Argon2 vectors and failure paths with address and undefined-behavior checks, vendored-file checksums, and offline Python walk-evaluator tests. |
| Android CI | Gradle debug build, lint, JVM/Robolectric tests, screenshot verification, coverage report, permission check and secret scanning. |
| Release-build job | Production-variant unsigned APK/AAB, release lint, APK package/version/SDK/permissions and four native ABIs, archive integrity and SHA256SUMS. No signing credentials. |
| Android devices | Real Android instrumentation on API 29, 31, 33, 35, 37; standard images without Play/ARCore exercise manual fallback, Android UI and native extraction. |
| Update rehearsal | `ci/sign` with a throwaway key; on API 29 and 37.0 emulators, a saved floor survives an update to a higher version and another key is refused. Both versions are the same code; it does not cover an older release, the release key or physical phones. |
| Security | Resolved runtime dependency inventory/SBOM, OSV dependency scan, optional CodeQL when enabled, and pinned dependency controls. |

Focused development tests should cover the relevant invariants before broader CI. Add a regression that fails before the fix; keep screenshot changes intentional and inspect rendered images. Don't remove assertions or skip a device merely to green a pipeline. Distinguish toolchain/download/emulator faults from product bugs by examining the failed job's logs and artifacts. Emulator tests prove app behavior but not camera or radio accuracy.

Synthetic model fixtures: [heatmap validation](../heatmap-validation.md). Physical trials: [walk accuracy procedure](../walk-validation.md), with actual supported phones and measured reference points. Report diagnostic vs measured results separately. For any UI snapshot change, compare light/dark, phone/tablet and large text where relevant. Avoid putting private floors, SSIDs, credentials or identifying traces in public CI artifacts.

## Releases

For the candidate decision, use the [beta readiness evidence matrix](beta-readiness.md).

Before beta or stable distribution, complete the [privacy and distribution review](privacy-release-review.md), including the external-provider and runtime-license inventory.

Follow the [release checklist and owner setup](https://github.com/datapagan1/wifi-heatmap/blob/main/CONTRIBUTING.md#releases). Only the owner authorizes a release, tag and credential setup; do not expose private signing keys, enable release flags or upload to Google Play on a routine change. Updates from a real older release remain untested until one exists ([#38](https://github.com/datapagan1/wifi-heatmap/issues/38)). Verify checksums and signing provenance for released artifacts.

## Developer troubleshooting

- Build tool/dependency errors: use the wrapper and pinned catalog, check dependency verification before adding checksums, and distinguish transient artifact retrieval errors from incompatible versions. Don't introduce disabled verification as a workaround.
- Test hangs: inspect logcat and lifecycle transitions; prefer reproducing a configuration change and testing retained state rather than retrying unchanged. Use actual instrumentation when a dialog/runtime behavior cannot be modeled reliably under Robolectric.
- Camera unavailable: verify phone support/runtime/camera permission physically; manual fallback must keep working. Emulator pictures cannot validate AR.
- Data loss/readings: inspect save state and durable reload; verify network identity/frequency, null values and stale tracking. Never log/export private IDs just to debug if redacted/synthetic examples suffice.
- Report issues with current main/PR head, reproduction steps, expected vs actual, affected Android/device modes and sanitized evidence. Follow issue-first review, conventional commits and no self-merge. Keep Markdown and code contracts current together.
