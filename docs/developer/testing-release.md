# Tests, CI and release workflow

The authoritative build and review instructions are [CONTRIBUTING.md](https://github.com/datapagan1/wifi-heatmap/blob/main/CONTRIBUTING.md) and the [workflow definitions](https://github.com/datapagan1/wifi-heatmap/tree/main/.github/workflows). Use the same pinned toolchain and checks locally where possible.

## Verification layers

| Check | What it establishes |
| --- | --- |
| ci/quality | Workflow syntax, Kotlin formatting, Detekt, native wall geometry with undefined-behavior checks, and offline Python walk-evaluator tests. |
| Android CI | Gradle debug build, lint, JVM/Robolectric tests, screenshot verification, coverage report, permission check and secret scanning. |
| Release-build job | Production-variant unsigned APK/AAB, release lint, APK package/version/SDK/permissions and four native ABIs, archive integrity and SHA256SUMS. No signing credentials. |
| Android devices | Real Android instrumentation on API 29, 31, 33, 35, 37; standard images without Play/ARCore exercise manual fallback, Android UI and native extraction. |
| Security | Resolved runtime dependency inventory/SBOM, OSV dependency scan, optional CodeQL when enabled, and pinned dependency controls. |

Focused development tests should cover the relevant invariants before broader CI. Add a regression that fails before the fix; keep screenshot changes intentional and inspect rendered images. Don't remove assertions or skip a device merely to green a pipeline. Distinguish toolchain/download/emulator faults from product bugs by examining the failed job's logs and artifacts. Emulator tests prove app behavior but not camera or radio accuracy.

Synthetic model fixtures: [heatmap validation](../heatmap-validation.md). Physical trials: [walk accuracy procedure](../walk-validation.md), with actual supported phones and measured reference points. Report diagnostic vs measured results separately. For any UI snapshot change, compare light/dark, phone/tablet and large text where relevant. Avoid putting private floors, SSIDs, credentials or identifying traces in public CI artifacts.

## Releases

Before beta or stable distribution, complete the [privacy and distribution review](privacy-release-review.md), including the external-provider and runtime-license inventory.

A normal PR/main Android CI run uploads `release-rehearsal-unsigned` containing an APK, AAB and SHA256SUMS at fixed rehearsal version 0.1.0/code 100. These files are not signed or intended for production installation or publication. Debug APKs are separate development artifacts.

The existing tagged release workflow accepts semantic version tags on reviewed main history, repeats checks, builds the production artifacts with the actual tag code/name, and can sign via a protected release-signing environment. Publishing and Play upload are explicitly gated. Only the owner authorizes a release, tag and credential setup; do not expose private signing keys, enable release flags or upload to Google Play on a routine change. Signed clean-install/upgrade rehearsal remains [#38](https://github.com/datapagan1/wifi-heatmap/issues/38). Verify checksums and signing provenance for released artifacts.

## Developer troubleshooting

- Build tool/dependency errors: use the wrapper and pinned catalog, check dependency verification before adding checksums, and distinguish transient artifact retrieval errors from incompatible versions. Don't introduce disabled verification as a workaround.
- Test hangs: inspect logcat and lifecycle transitions; prefer reproducing a configuration change and testing retained state rather than retrying unchanged. Use actual instrumentation when a dialog/runtime behavior cannot be modeled reliably under Robolectric.
- Camera unavailable: verify phone support/runtime/camera permission physically; manual fallback must keep working. Emulator pictures cannot validate AR.
- Data loss/readings: inspect save state and durable reload; verify network identity/frequency, null values and stale tracking. Never log/export private IDs just to debug if redacted/synthetic examples suffice.
- Report issues with current main/PR head, reproduction steps, expected vs actual, affected Android/device modes and sanitized evidence. Follow issue-first review, conventional commits and no self-merge. Keep Markdown and code contracts current together.
