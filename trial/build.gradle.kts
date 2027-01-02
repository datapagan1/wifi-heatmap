plugins {
    alias(libs.plugins.android)
    // Not used in code. It selects the app's Kotlin version over the older one built into AGP.
    alias(libs.plugins.serialization)
}

// A measuring tool, not part of WiFi Heatmap and never released. See README.md.
android {
    namespace = "dev.datapagan.heatmap.trial"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "dev.datapagan.heatmap.trial"
        minSdk = 29
        targetSdk = 37
        versionCode = 9
        versionName = "9"
        ndk.abiFilters += "arm64-v8a"
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents { beforeVariants(selector().withBuildType("release")) { it.enable = false } }

// The network files are not in the repository. With them, the same code is tested on a computer:
// ./gradlew :trial:testDebugUnitTest -PtrialNetworks=/folder/with/both/files
val networks = providers.gradleProperty("trialNetworks").orNull

dependencies {
    implementation(libs.arcore)
    implementation(libs.onnxruntime)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    if (networks != null) testImplementation(libs.onnxruntime.host)
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
    networks?.let { systemProperty("trialNetworks", it) }
    environment("ORT_DISABLE_TELEMETRY", "1")
}
