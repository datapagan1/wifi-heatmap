# Contributor setup

WiFi Heatmap is a single-module native Android app written primarily in Kotlin. The Android Gradle project includes Compose/Material 3 UI, Hilt, Room/DataStore storage, optional ARCore and an NDK C++ wall fitter. There is no separate backend service or required Play services dependency for manual surveying.

## Toolchain

Use the repository Gradle wrapper, JDK 21, Android SDK Platform 37.0, Build Tools 36.0.0, platform-tools, NDK 29.0.14206865 and Android Studio or equivalent tooling. The app supports Android 10/API 29 and newer. Check `gradle/libs.versions.toml`, `app/build.gradle.kts`, and the Android CI setup action for pinned versions rather than introducing different local versions. Set `ANDROID_HOME` and install the pinned SDK packages.

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest lintDebug
ci/quality
```

See [CONTRIBUTING.md](https://github.com/datapagan1/wifi-heatmap/blob/main/CONTRIBUTING.md) for all CI/check commands, dependency verification, screenshots and release instructions. For live camera accuracy use a supported physical phone, not an emulator.

## First contribution

1. Search for the existing GitHub issue; read its acceptance checks, decisions and active claims.
2. Comment what you will implement before editing. Work from current main in your own feature branch. Respect the owner/agent identity rules documented in [AGENTS.md](https://github.com/datapagan1/wifi-heatmap/blob/main/AGENTS.md); don't reuse someone else's credentials or edit an unassigned branch.
3. Keep changes scoped, add regressions for behavior that matters, and update relevant Markdown in the same PR. Run focused tests plus the repository quality checks. Use Commitizen-style subjects and link the issue.
4. Open a PR; an independent reviewer checks the latest exact revision. Resolve feedback and wait for every enabled check. Do not self-merge or push to main. Do not publish, sign or tag a release without the owner.

[Libraries and architecture](architecture.md), [data and coordinate contracts](data-model.md), and [testing/release](testing-release.md) give the project-specific context. Generated Kotlin reference is planned in #84; until generated, follow links to source and read KDoc/implementation together.
