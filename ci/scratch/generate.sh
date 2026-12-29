#!/usr/bin/env bash
set -euo pipefail
T=gradle/libs.versions.toml
room() { sed -i 's/^room = "2.8.4"/room = "2.8.5"/' $T; }
arcore() { sed -i 's/core:1\.54\.0/core:1.58.0/' $T; }
ksp() { sed -i '/^ksp = /s/2\.3\.6/2.3.16/' $T; }
hilt() { sed -i 's/^hilt = "2.59.2"/hilt = "2.61"/' $T; }
kotlin() { sed -i 's/^kotlin = "2.3.21"/kotlin = "2.5.0"/; s/serialization-json:1\.9\.0/serialization-json:1.13.0/' $T; }
combined() { room; arcore; ksp; hilt; }
kotlin_all() { kotlin; combined; }
kotlin24() { sed -i 's/^kotlin = "2.3.21"/kotlin = "2.4.21"/; s/serialization-json:1\.9\.0/serialization-json:1.13.0/' $T; }
kotlin25() {
  kotlin
  cat >> app/build.gradle.kts <<'K'

configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin" && requested.name == "kotlin-metadata-jvm") useVersion("2.5.0")
    }
}
K
}
"$1"
git diff --exit-code $T && { echo "no version change" >&2; exit 1; }
# Cold cache, so parent POMs are resolved and recorded.
export GRADLE_USER_HOME; GRADLE_USER_HOME=$(mktemp -d)
debug=(assembleDebug assembleDebugAndroidTest lintDebug createDebugUnitTestCoverageReport)
release=(assembleRelease bundleRelease)
rc=0
./gradlew --continue --write-verification-metadata sha256 "${debug[@]}" 2>&1 | tee generate-debug.log || { sleep 90; ./gradlew --continue --write-verification-metadata sha256 "${debug[@]}" 2>&1 | tee -a generate-debug.log; } || rc=1
./gradlew --continue --write-verification-metadata sha256 "${release[@]}" 2>&1 | tee generate-release.log || rc=1
python3 ci/scratch/publisher.py | tee publisher-check.txt || rc=1
echo "SHA256 $(sha256sum < gradle/verification-metadata.xml)"
echo "PATCH $(git diff gradle/verification-metadata.xml | gzip -9 | base64 -w0)"
[[ $rc == 0 ]] || exit 1
./gradlew "${debug[@]}" 2>&1 | tee verify-debug.log
./gradlew "${release[@]}" 2>&1 | tee verify-release.log
./gradlew runtimeCoordinates
ci/permissions
git diff --stat
