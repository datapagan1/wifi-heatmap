# Contributor setup

WiFi Heatmap is a native Android app written primarily in Kotlin. The Gradle project has two modules: `:app`, and `:trial`, a [separate test app](https://github.com/datapagan1/wifi-heatmap/blob/main/trial/README.md) for phone experiments that is never part of a release. The app includes Compose/Material 3 UI, Hilt, Room/DataStore storage, optional ARCore and an NDK C++ wall fitter. There is no separate backend service or required Play services dependency for manual surveying. The project is licensed under [LGPL 2.1](https://github.com/datapagan1/wifi-heatmap/blob/main/LICENSE).

## Toolchain

Use the repository Gradle wrapper, JDK 21, Android SDK Platform 37.1, Build Tools 36.0.0, platform-tools, NDK 29.0.14206865 and Android Studio or equivalent tooling. The app supports Android 10/API 29 and newer. Check `gradle/libs.versions.toml`, `app/build.gradle.kts`, and the Android CI setup action for pinned versions rather than introducing different local versions. Set `ANDROID_HOME` and install the pinned SDK packages. The repository `ci/quality` tool downloads are currently intended for Linux x86-64; have g++ and Python 3 available. Use CI for the full check suite if your development host differs.

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest lintDebug
ci/quality
```

See [CONTRIBUTING.md](https://github.com/datapagan1/wifi-heatmap/blob/main/CONTRIBUTING.md) for all CI/check commands, dependency verification, screenshots and release instructions. For live camera accuracy use a supported physical phone, not an emulator.

## Forking and renaming

The package/application ID `dev.datapagan.heatmap` is used outside the Gradle application configuration. If you change it, review Kotlin package/manifest declarations, the native JNI function names in `app/src/main/jni/*.cpp`, the package checks in `ci/release-build`, instrumentation target in `ci/emulator`, package-specific permissions in `ci/permissions.txt`, and the Play package setting in `.github/workflows/release.yml`. Re-run native, permission, and release checks; use your own signing identity and do not assume installations under another ID can read existing private app data.

## First contribution

1. Search for the existing GitHub issue; read its acceptance checks, decisions and active claims.
2. Comment what you will implement before editing. Work from current main in your own feature branch. Respect the owner/agent identity rules documented in [AGENTS.md](https://github.com/datapagan1/wifi-heatmap/blob/main/AGENTS.md); don't reuse someone else's credentials or edit an unassigned branch.
3. Keep changes scoped, add regressions for behavior that matters, and update relevant Markdown in the same PR. Run focused tests plus the repository quality checks. Use Commitizen-style subjects and link the issue.
4. Open a PR; an independent reviewer checks the latest exact revision. Resolve feedback and wait for every enabled check. Do not self-merge or push to main. Do not publish, sign or tag a release without the owner.

[Repository layout](repository-layout.md), [libraries and architecture](architecture.md), [data and coordinate contracts](data-model.md), and [testing/release](testing-release.md) give the project-specific context. The [beta readiness matrix](beta-readiness.md) distinguishes verified build behavior from remaining physical and owner gates. The [capture and reconstruction research index](research.md) collects experimental capture, replay, geometry and trajectory guides. The generated reference complements these pages and links back to the implementation.

## Generated Kotlin reference

Generate the navigable HTML reference (Dokka, pinned through the version catalog) from your checked-out commit:

```sh
./gradlew :app:dokkaGeneratePublicationHtml "-PdocsRevision=$(git rev-parse HEAD)"
```

Open `build/docs/kotlin-reference/index.html`. The [Kotlin reference workflow](https://github.com/datapagan1/wifi-heatmap/actions/workflows/docs-reference.yml) also attaches a ZIP artifact to each successful run; extract it before opening the index. The artifact expires after 14 days. The generated public and internal declarations describe app implementation, not a supported external SDK. Source links are tied to the generated revision, while uncommitted local changes are not represented by those links. This workflow does not publish to a public site or sign a release.
