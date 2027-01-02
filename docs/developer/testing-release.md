# Tests, CI and release workflow

The authoritative build and review instructions are [CONTRIBUTING.md](https://github.com/datapagan1/wifi-heatmap/blob/main/CONTRIBUTING.md) and the [workflow definitions](https://github.com/datapagan1/wifi-heatmap/tree/main/.github/workflows). Use the same pinned toolchain and checks locally where possible.

## Verification layers

| Check | What it establishes |
| --- | --- |
| ci/lint | ShellCheck for `ci/` and workflow scripts, workflow syntax, Kotlin formatting, Detekt, Ruff lint/format for Python, Biome lint for the portal, and clang-format for our own C++. |
| ci/tidy | clang-tidy on our own C++, with the build flags of the pinned NDK. Runs in the `android` job. |
| ci/test-host | Native wall geometry with undefined-behavior checks, Argon2 vectors and failure paths with address and undefined-behavior checks, vendored-file checksums, and offline Python tests. |
| ci/quality | Runs both lint and host tests above. |
| Android CI | Gradle debug build, lint, JVM/Robolectric tests, screenshot verification, coverage report, permission check and secret scanning. |
| Release-build job | Production-variant unsigned APK/AAB, release lint, APK package/version/SDK/permissions and four native ABIs, archive integrity and SHA256SUMS. No signing credentials. |
| Android devices | Real Android instrumentation on API 29, 31, 33, 35, 37; standard images without Play/ARCore exercise manual fallback, Android UI and native extraction. |
| Update rehearsal | On API 29 and 37.0 emulators, Android rejects a different signing key and then accepts a higher version signed with the original throwaway key. After each attempt the test checks two saved surveys, a recoverable walk draft and the exact bytes of the plan PNG and survey XYZ file. It also checks that a separate synthetic recording remains listed as complete and retains its light reading. Both builds use the same source. Older releases, production signing and physical phones remain untested here. |
| Security | Resolved runtime dependency inventory/SBOM, OSV dependency scan, optional CodeQL when enabled, and pinned dependency controls. |

Focused development tests should cover the relevant invariants before broader CI. Add a regression that fails before the fix; keep screenshot changes intentional and inspect rendered images. Don't remove assertions or skip a device merely to green a pipeline. Distinguish toolchain/download/emulator faults from product bugs by examining the failed job's logs and artifacts. Emulator tests prove app behavior but not camera or radio accuracy.

Synthetic model fixtures: [heatmap validation](../heatmap-validation.md). Physical trials: [walk accuracy procedure](../walk-validation.md), with actual supported phones and measured reference points. Report diagnostic vs measured results separately. For any UI snapshot change, compare light/dark, phone/tablet and large text where relevant. Avoid putting private floors, SSIDs, credentials or identifying traces in public CI artifacts.

## Repeatable internal test installs

Ordinary `debug-apk` builds use temporary debug keys, so Android may refuse updates. The optional
`internal-test-apk` separately re-signs the tested debug APK with an owner-controlled test identity.
It is **not a release**. It runs only after successful build checks on pushes to `main` when the owner
enables it. Normal builds, pull requests, forks, tags and emulator jobs never receive this key.
The regular CI signing rehearsal uses a fresh throwaway key instead. A test key can replace the app
and access its local data, so use synthetic floors on a test device and never reuse a production or
personal debug key.

### Owner setup (once)

1. On a trusted local computer with OpenSSL, run the following outside the repository. No Java
   installation is required. If a browser terminal is necessary, an **owner-controlled** private
   GitHub Codespace is an alternative: create the files outside its checkout, download the backup
   securely, and delete the temporary files and Codespace afterwards. Do not generate the key
   in an online key generator, shared agent session or chat.

   ```sh
   umask 077
   work=$(mktemp -d)
   cd "$work"
   openssl req -x509 -newkey rsa:3072 -sha256 -nodes -days 3650 \
     -subj '/CN=WiFi Heatmap INTERNAL TEST ONLY' -keyout key.pem -out cert.pem
   openssl pkcs12 -export -out wifi-internal-test.p12 \
     -inkey key.pem -in cert.pem -name androiddebugkey -passout pass:android
   openssl x509 -in cert.pem -outform DER | openssl dgst -sha256
   rm -f key.pem cert.pem
   ```

   The certificate SHA-256 digest is public; record its 64 lowercase hex characters.
   The conventional debug password is public, not a security boundary: move a secure backup of
   `wifi-internal-test.p12` to an encrypted vault/storage you control. If lost, the app cannot be
   updated with the same test identity and another data-safe migration may be necessary.

   If you already deleted `cert.pem`, recover the public fingerprint directly from the
   PKCS12 file (do not hash the keystore file itself):

   ```sh
   set -o pipefail
   openssl pkcs12 -in wifi-internal-test.p12 -clcerts -nokeys -passin pass:android | openssl x509 -outform DER | openssl dgst -sha256
   ```

   On a trusted Android device using Termux, keep the original PKCS12 in Termux's private
   directory. To retain an encrypted copy accessible outside Termux, grant its shared-storage
   access and use [GnuPG from the Termux repository](https://github.com/termux/termux-packages/tree/master/packages/gnupg).
   Run these commands separately from the directory containing the keystore:

   ```sh
   termux-setup-storage
   pkg install gnupg
   gpg -c wifi-internal-test.p12
   cp wifi-internal-test.p12.gpg ~/storage/downloads/
   ```

   Choose a strong backup passphrase, not the public debug password. Store that passphrase
   separately in a secure password manager. The encrypted `.p12.gpg` file is visible in Downloads;
   never put the unencrypted PKCS12, private PEM or Base64 secret in shared storage.
   Verify the encrypted copy decrypts to the same file before relying on it. Wait for any
   other GnuPG operations to finish, then stop gpg-agent so it forgets cached passphrases.
   Enter the backup passphrase from your password manager when prompted, not from memory:

   ```sh
   gpgconf --kill gpg-agent
   set -o pipefail
   sha256sum wifi-internal-test.p12
   gpg -d ~/storage/downloads/wifi-internal-test.p12.gpg | sha256sum
   ```

   These two **file** checksums should match (they are not the certificate fingerprint above).
   Keep a second encrypted copy outside the phone; uninstalling Termux can delete its private
   files. To recover the original PKCS12 later, decrypt into a trusted private directory
   with `umask 077`, not Downloads, and recheck the certificate fingerprint. Never upload
   the private key or backup into a repository, chat or CI artifact.

2. In GitHub repository **Settings → Environments**, create `internal-test-signing` and set
   **Deployment branches and tags → Selected branches and tags** to branch `main` only (not tags).
   An owner reviewer can add another approval gate if supported. Restricting branches does not
   protect against someone able to alter workflows on trusted main. See
   [GitHub environments](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments).
   Private repositories require GitHub Pro/Team/Enterprise for environment secrets; if unsupported,
   stop and discuss alternatives, rather than silently using a repository-wide secret.
3. Set the environment secret `DEBUG_KEYSTORE_B64` to the single-line Base64 of the keystore.
   On macOS, `base64 < wifi-internal-test.p12 | tr -d '\n' | pbcopy` copies it without printing it;
   use a trusted local clipboard equivalent elsewhere. In an owner Codespace, use
   `base64 < wifi-internal-test.p12 | tr -d '\n' > key-base64.txt`, download that file and the
   PKCS12 backup from the temporary folder with the owner's editor, then remove the cloud copies
   and delete the Codespace. Open the text file only on your trusted device, copy the value,
   paste it only in GitHub's environment secret field, then clear the clipboard and delete the
   redundant Base64 text file. Base64 is not encryption. Never share it via chat, issue, artifact,
   source control or logs. Neither reviewer needs to see this value.
4. Under **Settings → Secrets and variables → Actions → Variables**, add repository variable
   `DEBUG_CERT_SHA256` = the public digest only after environment restrictions and secret are in
   place. This must be a **repository variable**, not a secret or environment variable. If it is only set in those other locations, the job is skipped; an unset/empty repository variable has the same effect. If present but
   malformed, or the key is missing/invalid/mismatched, signing fails instead of falling back to
   a temporary key. The standard `debug-apk` remains available, signed with a temporary key.

### Verify and migrate safely

After two distinct successful pushes on `main`, sign in to GitHub and download the exact runs'
`internal-test-apk` ZIPs. Unzip locally, run `sha256sum --check SHA256SUMS`
(macOS `shasum -a 256 -c SHA256SUMS`) and compare both `CERT-SHA256` files to the owner-pinned
fingerprint. Verify `BUILD-COMMIT` matches each run; with SDK tools, use
`apksigner verify --print-certs app-debug.apk` too. Matching certificates establish the signing
identity, not actual upgrade success. On a disposable supported phone, install the first, create
a synthetic floor, then install the second over it and verify floors/history and draft recovery
are intact. Do not downgrade to older builds.

For an existing temporary debug installation Android will reject the different key. Back up
every floor and confirm the files are usable; export needed research recordings separately to
private storage (raw ZIPs are unencrypted), and preserve passphrases. Do not uninstall or clear
storage merely because the update is rejected. Only after confirming the backups are sufficient
and accepting loss of other unexported local state may the owner choose a one-time migration to a
fresh install and restore floors. Otherwise preserve the current install and use another test
device. Do not install ordinary `debug-apk` over an internal-test install. Future production
releases have their own signing identity and a separate migration.

[Android apksigner documentation](https://developer.android.com/tools/apksigner).
This workflow is not authorization to sign or publish a production release.

## No-walk reconstruction comparison (internal debug build)

This tests the local reconstruction/report screens on a **finished recording already on the
phone**. It is not a request for a new walk and does not establish physical mapping accuracy.

1. Use a verified `internal-test-apk` for the intended commit. Check the digest, signing certificate,
   package and nondecreasing version code; back up existing data and install **over** the existing
   internal-test app. If Android refuses the upgrade, stop rather than uninstalling.
2. Open **Settings → Recordings → Compare recording** on a completed recording, then select a
   segment. No finished recording? Report that and stop; do not capture another just for this check.
3. If offered, choose **New measured depth comparison**. Note the cached floor height and late
   variation, or the refusal message. Confirm only a plausible floor; refusal is valid evidence.
   Run **more walls (fixed 0.7)**, then open the same segment again and run **fewer walls (median)**.
   Each comparison is a separate, local candidate; neither modifies the recording or any floor.
4. If offered, open **Raw depth confidence report** on the same recorded segment. Copy only its
   numeric text. Compare *matched same-image* and *previous-image* confidence using their identical
   empty-pixel denominator. The all-image count includes unmatched frames; it is not the control.
   Few empty pixels or similar shares are inconclusive; this diagnostic does not enable raw geometry.

| Report in words or numbers only | What it helps establish |
| --- | --- |
| Build commit, device model/Android version, approximate elapsed time, success/cancel/refusal | Reproducibility and usability |
| Cached floor estimate/late variation | Whether the current floor gate permits a comparison |
| Which measured mode looks closer; missing or invented walls in broad terms | Coverage versus false wall trade-off, not metric ground truth |
| Raw diagnostic counts (if available) | Necessary but insufficient evidence of depth/confidence consistency |

Keep private floor layouts, locations, coordinates, SSIDs, screenshots and recording files on the
device. Do not upload a recording for this protocol. A successful comparison is still exploratory:
the [physical walk accuracy procedure](../walk-validation.md) and
[beta readiness gates](beta-readiness.md) remain required.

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
