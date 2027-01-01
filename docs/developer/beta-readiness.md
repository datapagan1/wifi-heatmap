# Beta readiness and device evidence

This is the decision record for [#40](https://github.com/datapagan1/wifi-heatmap/issues/40),
not an approval to distribute. Start with the [first physical phone trial](first-phone-trial.md) before the full matrix.
A green build establishes automated behavior, not physical
radio accuracy, AR tracking, or phone compatibility. Keep the stable decision separate
([#41](https://github.com/datapagan1/wifi-heatmap/issues/41)).

## January 4 internal candidate

An internal build of what the app does today, for the owner to try. It is not a beta and is not
published. Scope as discussed in [#40](https://github.com/datapagan1/wifi-heatmap/issues/40#issuecomment-8258543700):

| In | Not in |
| --- | --- |
| Drawn, imported and walked surveys, heatmap, 3D view, comparison | Automatic final walls from the new reconstruction. Walk & Scan keeps its marked, editable estimates |
| Backup, restore, recovery, recording and export | Correction of the walked path |
| Saving a reconstructed plan as a separate estimated floor, in test builds only | Splat training inside the app |
| An installable, owner-key-signed internal test APK and a rehearsed unsigned release build | A release tag, production signing or publishing |

**Known limits to state in its notes**

- **Walls from a walk can be missing or wrong.** An earlier build found few or no usable walls on the
  S24+. The current one has not been tried there.
- **Position can drift** during a walk. How much has not been measured on a phone.
- Heatmap values between readings are estimates.
- Camera walks have been tried on one phone model only.
- Research recordings are not encrypted. Floor backups are, and a lost passphrase cannot be recovered.
- A gate below without a result counts as **not tested**, not as passed.

**How to scan**

Walk slowly, pause at corners and doorways, and let each view overlap the last. The owner is
[fine with a slow scan](https://github.com/datapagan1/wifi-heatmap/issues/40#issuecomment-8260069117)
if it is reliable. We have not measured which speed is slow enough, and a failed scan is not
automatically the user's mistake: record what the app reported.

**Steps for the candidate commit**

1. Finish the [phone session](first-phone-trial.md) and fix data loss and crashes it finds.
2. Freeze the commit. Every enabled check, the five emulators and the update rehearsal pass on it.
3. Record commit, version, run and artifact SHA-256 under [Owner decision](#owner-decision).
4. The owner installs an **installable test APK of the same commit** and confirms that a backup
   restores and a walk can be finished. The unsigned rehearsal artifact cannot be installed.

For step 4, back up first and
[compare the signing certificates](testing-release.md#verify-and-migrate-safely). Debug builds from CI
may each have another key, and Android then refuses the update. Do not uninstall or clear storage to
get around that. [Repeatable test installs](testing-release.md#repeatable-internal-test-installs) avoid
it. The owner configured the key on January 1; two successful main runs verified the same
certificate. Prefer the verified `internal-test-apk` for repeatable test installs. This does not
authorize replacing a differently signed existing installation.

## Internal signing checkpoint (January 1)

Two main runs completed every enabled check and produced the same signed APK bytes
(package `dev.datapagan.heatmap`, version `0.1.0-debug`, version code 100). ZIP digests, embedded build commits, file checksums and actual APK signatures were checked
independently. See [#189](https://github.com/datapagan1/wifi-heatmap/issues/189#issuecomment-8281267904).

| Main run | Revision | Result |
| --- | --- | --- |
| [First signed build](https://github.com/datapagan1/wifi-heatmap/actions/runs/53138488611) | `ef390c7` | Owner test artifact handed off; no phone result yet |
| [Second signed build](https://github.com/datapagan1/wifi-heatmap/actions/runs/53138799703) | `1dc2cc2` | Identical APK and certificate; CI-only changes |

The second run establishes repeatable signing, not an upgrade to a distinct APK. A later
owner-authorized signed APK must preserve a disposable floor, survey history, draft,
images, geometry and any separate test recordings in an actual update. Never uninstall
or clear storage to force that test. Neither run is the frozen candidate or production release.

## Evidence at the current development checkpoint

Baseline: main [b11a4c2](https://github.com/datapagan1/wifi-heatmap/tree/b11a4c2b2ff4eb7d22e5ea2b1ee0345c4467d97afc7647c9dd786e157601cc3d),
December 30. This is a **development checkpoint**, not a signed release candidate.
The following reviewed PR checks passed, including later source work; rerun the enabled checks against the actual candidate
and record its revision, build type, version and artifact digest.

| Evidence | What it establishes | What it does not establish |
| --- | --- | --- |
| [#172 device checks](https://github.com/datapagan1/wifi-heatmap/actions/runs/52659368190) | Actual API 29, 31, 33, 35, 37.0 emulators: 10 tests each, including native and manual fallback. | Live ARCore, RF accuracy, thermal profile, real system-bar and camera overlays. |
| [#173 device checks](https://github.com/datapagan1/wifi-heatmap/actions/runs/52657286497) | Real Android encrypted floor backup and restore, wrong passphrase/tag refusal, image and geometry hashes, stored reload and synthetic cleanup. All five emulators passed; 576 MiB large heap reported. | Real-document-provider UX, fresh installation on another phone, near-64 MiB **floor** backup on a constrained device. |
| [#172 Android CI](https://github.com/datapagan1/wifi-heatmap/actions/runs/52659368212) and [security](https://github.com/datapagan1/wifi-heatmap/actions/runs/52659368194) | Quality, unit/UI, lint, unsigned release build, dependency controls; CodeQL was disabled. | Production signing, no known product defects, legal or distribution clearance. |
| [#175 device checks](https://github.com/datapagan1/wifi-heatmap/actions/runs/52667866247), tested [127e2d3](https://github.com/datapagan1/wifi-heatmap/commit/127e2d317fbbe929fe7da864e536093fad212ca1db6fe652aa56eb1839b4450e) | API 29, 31, 33, 35, 37.0: real surface H.264 encode (640×360), five decoded frames and coded-row orientation/timestamp assertions; 11 tests each. | HEVC hardware, ARCore texture orientation/calibration, concurrent depth/video, device driver stalls, sustained phone performance. |
| [#174 host checks](https://github.com/datapagan1/wifi-heatmap/actions/runs/52657875960) | Validated capture prefix, source coverage, native timestamp spans and explicit pose links; 59 Python tests. | Continuous acquisition, synchronized clocks or spatial accuracy on a phone. |
| [#159](https://github.com/datapagan1/wifi-heatmap/pull/159), [#379](https://github.com/datapagan1/wifi-heatmap/pull/379), [#389 device checks](https://github.com/datapagan1/wifi-heatmap/actions/runs/53139828751) | Throwaway-key wrong-signer refusal and same-signer higher-version update on API 29 and 37.0; two saved surveys, recoverable walk, exact plan PNG and survey XYZ bytes preserved. | Production keys, older source versions, separate recordings or physical device upgrade. |
| [#380](https://github.com/datapagan1/wifi-heatmap/pull/380) | Host accessibility regression: ping sample inspection in portrait and landscape at 200% font. | TalkBack speech, focus traversal and usability on a phone. |
| [#381](https://github.com/datapagan1/wifi-heatmap/pull/381) and [#387](https://github.com/datapagan1/wifi-heatmap/pull/387) | Host summary of sanitized performance samples and emulator heap diagnostics. | Actual sustained phone power, heat, memory and reliability. |
| [#388](https://github.com/datapagan1/wifi-heatmap/pull/388) | A simulated allocation refusal preserves the prior encrypted backup byte-for-byte; restored synthetic floor, image and geometry checked. | Real memory pressure or document-provider behavior. |

## Physical and owner gates

The linked issues are the acceptance authority. Each row remains **pending** until its
app revision, actual device and result are recorded. Evidence from a different commit is
not automatically credited to a newer candidate; record a reviewed impact decision or rerun. An unavailable source is not a
successful measurement; a deliberately limited workflow may be a beta scope decision,
but not a hidden failure. Keep reproducible faults as linked issues.

| Gate | Trial still required |
| --- | --- |
| Saved state and recovery: [#17](https://github.com/datapagan1/wifi-heatmap/issues/17) | On a synthetic calibrated floor, process-kill/reopen, Keep and Discard, normal Finish; verify earlier surveys, walls, scale and last durable checkpoint. |
| AR placement, rooms, geometry: [#23](https://github.com/datapagan1/wifi-heatmap/issues/23), [#198](https://github.com/datapagan1/wifi-heatmap/issues/198) (includes #24), [#69](https://github.com/datapagan1/wifi-heatmap/issues/69), [#165](https://github.com/datapagan1/wifi-heatmap/issues/165) | [Measured walk route](../walk-validation.md) on at least two supported phones, with and without Depth where possible; check standalone/aligned drift, actual image/texture/depth dimensions where observable, wall/door and distance error. Agree tolerances before judging. |
| Radio: [#25](https://github.com/datapagan1/wifi-heatmap/issues/25), [#26](https://github.com/datapagan1/wifi-heatmap/issues/26), [#47](https://github.com/datapagan1/wifi-heatmap/issues/47) | Controlled local endpoint and roaming with identifiers disabled: compare actual throughput/latency/loss, rejected probes, consent, timeout and data caps; same-SSID multi-AP, different-SSID refusal, unknown/redacted uncertainty and no mobile fallback. |
| Portable recovery: [#30](https://github.com/datapagan1/wifi-heatmap/issues/30), [#150](https://github.com/datapagan1/wifi-heatmap/issues/150), [#39](https://github.com/datapagan1/wifi-heatmap/issues/39) | [Near-limit full-floor trial](../performance-validation.md#encrypted-backup-memory-and-recovery-gate), actual provider/secure UI, wrong passphrase/tag, clean test-profile reinstall and second phone, new IDs, no partial store, no weaker cryptography. New floor exports are encrypted; legacy ZIP is restore-only. |
| Accessible operation: [#34](https://github.com/datapagan1/wifi-heatmap/issues/34), [#40](https://github.com/datapagan1/wifi-heatmap/issues/40) | [Actual TalkBack walkthrough](../user-guide/manual-and-import.md#use-the-floor-plan-with-talkback), spoken units and visible focus, place/inspect points and walls; large text, portrait/landscape, themes, wallpaper and system bars; no clipping or unreadable controls. Desktop keyboard/pointer/fold follow-up [#157](https://github.com/datapagan1/wifi-heatmap/issues/157) is separately deferred. |
| Privacy and distribution: [#37](https://github.com/datapagan1/wifi-heatmap/issues/37) | [Technical review](privacy-release-review.md): permissions denied/granted, local deletion, ordinary export disclosure and provider traffic with synthetic data; actual signed artifact/license inventory, current ARCore notice requirements and owner-approved distribution disclosures. |
| Release rehearsal: [#38](https://github.com/datapagan1/wifi-heatmap/issues/38) | Owner-authorized candidate signature/checksum and exact package/SDK/permissions; safe clean install and upgrade on oldest/newest supported variants. Owner alone manages production signing key and its safe backup; no actual older released build exists at this checkpoint; record that gap. |
| Long-survey reliability: [#39](https://github.com/datapagan1/wifi-heatmap/issues/39) | [Physical performance trial](../performance-validation.md): repeat manual and AR modes, memory/thermal/battery, frame and checkpoint latency, low storage and background. A real constrained phone must handle valid encrypted backups safely. |
| Live field: [#92](https://github.com/datapagan1/wifi-heatmap/issues/92), [#98](https://github.com/datapagan1/wifi-heatmap/issues/98) | [Overlay trial](../walk-validation.md#live-ar-signal-view-separate-visualperformance-check): measured/stale dots, estimated transparent field, tracking interruption/recovery, recentering and legibility. No directional RF imaging or occlusion claims. |
| Recordings: [#151](https://github.com/datapagan1/wifi-heatmap/issues/151) | [Capture trial](../performance-validation.md#foreground-capture-trial): source state, opt-outs, stop/background, drops, storage exhaustion, thermal behavior, valid-prefix recovery, private storage, deliberate export/delete; real ARCore texture orientation and depth/video concurrency. Camera-only video is implemented after the initial baseline; distinguish unsupported, disabled, enabled with zero frames, and actual successful capture. Floor backups are encrypted; research recordings are not encrypted. |

Use the [bug-report form](../user-guide/index.md#report-a-bug) with synthetic text only to test
the signed-in GitHub prefill and offline share; close without submitting. Verify failed/cancelled
exports with an actual provider. Do not clear the user's personal installation, alter its heap
limits, fill its storage, publish logs or upload a real recording for these trials.

## Device matrix

Android API 29 is the declared minimum. The
[ARCore Depth catalog](../user-guide/arcore-depth-devices.md) describes vendor/API availability,
not app validation. The Galaxy S24+ is listed for Depth; that is not proof of actual app support.
Use a real test phone with Depth, another supported phone (preferably without Depth or with
Depth disabled for the fallback), and a constrained-memory device for the backup gate.
The same phone can satisfy multiple roles only when actually tested.

Duplicate this blank row for each physical model/OS/runtime combination and candidate:

| Model / variant | Android / API | Build / revision | ARCore / Depth | Manual | Walk and field | Backup | Capture | Evidence / limitations |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Galaxy S24+ (SM-S926B) | 17 | [7a782cd](https://github.com/datapagan1/wifi-heatmap/commit/7a782cd) and [f2ce5e7](https://github.com/datapagan1/wifi-heatmap/commit/f2ce5e7), debug | ARCore 1.58.263130293; vendor-listed for Depth | Not tested since the new editor | **Limited:** see below | Not tested | Not tested | Development builds, not the candidate |

**Galaxy S24+, reported by the owner on December 30**

- **Tracking: pass.** A whole-home walk of 229 s had 3 losses and 0.43 s of lost time
  ([#183](https://github.com/datapagan1/wifi-heatmap/issues/183#issuecomment-8219848175)). The next
  default build held too. This says nothing about drift.
- **Details after a walk: pass.** The crash is gone
  ([#182](https://github.com/datapagan1/wifi-heatmap/issues/182)).
- **Walls: failed on those builds.** Few or no usable walls
  ([#198](https://github.com/datapagan1/wifi-heatmap/issues/198)). The current build has not been
  tested.
- The separate depth trial app ran there as well
  ([results](https://github.com/datapagan1/wifi-heatmap/issues/282#issuecomment-8252289873)). It
  measures memory and time with synthetic pictures and is no evidence for this app.

For each feature use **pass**, **fail**, **limited** (describe the limitation), **unavailable**
(relevant hardware/runtime confirmed absent), or **not tested**. Record actual camera/location
permissions, ARCore runtime version if present, build type/version/commit and a sanitized issue
or result link. Do not label a vendor-listed device app-supported until the corresponding workflow
passes. Do not publish device serials, Wi-Fi names/BSSIDs, personal plans or recordings.

For an individual gate, record one sanitized evidence row:

| Issue / trial | Tested commit / version / build | Device | Result | Evidence or limitation |
| --- | --- | --- | --- | --- |
| #40 example (template only) | Not recorded | Not recorded | Not tested | No result |

## Owner decision

- Candidate version, revision and artifact digest: pending.
- Physical evidence and confirmed limits: pending.
- Outstanding failures, explicitly deferred scope and mitigation: pending.
- Proposed beta channel and feedback process: pending owner decision.
- Owner go / no-go and date: **not decided**.

A beta approval does not authorize distribution, signing credentials or publication.
Publishing the documentation portal ([#83](https://github.com/datapagan1/wifi-heatmap/issues/83))
is also an owner-only decision.
Stable approval follows actual beta feedback and a separate owner decision in #41.
