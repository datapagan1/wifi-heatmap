import java.net.URI
import org.jetbrains.dokka.gradle.engine.parameters.VisibilityModifier

plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.compose)
    alias(libs.plugins.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.dokka)
}

// The only version. Android's version code is derived from it.
val appVersion = providers.gradleProperty("appVersion").get()
val appVersionCode = run {
    val parts = Regex("""(0|[1-9]\d{0,4})\.([1-9]?\d)\.([1-9]?\d)""").matchEntire(appVersion)
    val (major, minor, patch) = requireNotNull(parts) {
        "appVersion '$appVersion' must be major.minor.patch without leading zeros, " +
            "minor and patch at most 99, major at most 99999"
    }.destructured
    val code = major.toInt() * 10000 + minor.toInt() * 100 + patch.toInt()
    require(code > 1) { "appVersion '$appVersion' is too low: its version code must exceed 1" }
    code
}

// The network files are not in the repository. With them, src/test/networks is tested as well.
val networks = providers.gradleProperty("trialNetworks").orNull

android {
    namespace = "dev.datapagan.heatmap"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    ndkVersion = "29.0.14206865"
    externalNativeBuild { ndkBuild { path = file("src/main/jni/Android.mk") } }
    defaultConfig {
        applicationId = "dev.datapagan.heatmap"
        minSdk = 29
        targetSdk = 37
        externalNativeBuild { ndkBuild { arguments += "APP_STL=c++_static" } }
        versionCode = appVersionCode
        versionName = appVersion
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    val supportedAbis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
    buildTypes {
        debug {
            versionNameSuffix = "-debug"
            enableUnitTestCoverage = true
            val emulatorOnly = providers.gradleProperty("emulatorOnly").orNull == "true"
            ndk.abiFilters += if (emulatorOnly) listOf("x86_64") else supportedAbis
        }
        release { ndk.abiFilters += supportedAbis }
    }
    buildFeatures { compose = true }
    // Learned depth needs more memory than 32-bit phones can give; x86 is only our emulators.
    packaging.jniLibs.excludes += listOf("armeabi-v7a", "x86", "x86_64").map { "lib/$it/libonnxruntime*.so" }
    // ci/rehearse builds the instrumentation APK for the release variant.
    testBuildType = providers.gradleProperty("testBuildType").getOrElse("debug")
    sourceSets.getByName("main").assets.srcDir(rootProject.file("compliance"))
    if (networks != null) sourceSets.getByName("test").kotlin.directories += "src/test/networks/java"
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.material)
    implementation(libs.icons)
    implementation(libs.activity)
    implementation(libs.lifecycle.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.preferences)
    implementation(libs.json)
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    implementation(libs.hilt.runtime)
    ksp(libs.hilt.compiler)
    implementation(libs.arcore)
    implementation(libs.onnxruntime)
    implementation(libs.okhttp)
    if (networks != null) testImplementation(libs.onnxruntime.host)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.tests)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.tests)
    androidTestImplementation(libs.runner)
    debugImplementation(libs.compose.testManifest)
}

// Screenshot updates are explicit. Verification must never replace a reviewed image.
val recordScreens = providers.gradleProperty("recordScreens").orNull == "true"
tasks.withType<Test>().configureEach {
    networks?.let { systemProperty("trialNetworks", it) }
    environment("ORT_DISABLE_TELEMETRY", "1")
    systemProperty("roborazzi.test.record", recordScreens)
    systemProperty("roborazzi.test.verify", !recordScreens)
    systemProperty("roborazzi.test.compare", !recordScreens)
    inputs.dir("src/test/screenshots")
    // Writes documentation pictures, so it is not a check.
    if (!recordScreens) exclude("**/DocsImagesTest*")
}

// Export resolved runtime coordinates rather than guessing transitive versions from the catalog.
tasks.register("runtimeCoordinates") {
    val runtime = configurations.named("releaseRuntimeClasspath")
    val output = layout.buildDirectory.file("security/runtime.txt")
    doLast {
        val modules = runtime.get().incoming.resolutionResult.allComponents
            .mapNotNull { it.id as? ModuleComponentIdentifier }
            .map { "${it.group}:${it.module}:${it.version}" }.sorted()
        check(modules.isNotEmpty())
        output.get().asFile.apply {
            parentFile.mkdirs()
            writeText(modules.joinToString("\n"))
        }
    }
}

// Hilt 2.61 cannot read Kotlin 2.5 metadata. Remove this once a Hilt release supports it.
configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin" && requested.name == "kotlin-metadata-jvm") {
            useVersion(libs.versions.kotlin.get())
        }
    }
}

// Generated reference: internal app implementation, not a public library SDK.
val docsRevision = providers.gradleProperty("docsRevision").orElse("main")
dokka {
    dokkaPublications.html {
        moduleName.set("WiFi Heatmap")
        // A full SHA is wider than a compact reference header. Source URLs retain the exact SHA.
        moduleVersion.set(docsRevision.map { revision ->
            if (revision.matches(Regex("[0-9a-f]{40}([0-9a-f]{24})?"))) revision.take(12) else revision
        })
        outputDirectory.set(rootProject.layout.buildDirectory.dir("docs/kotlin-reference"))
        includes.from(rootProject.file("docs/developer/reference-module.md"))
        suppressInheritedMembers.set(true)
        suppressObviousFunctions.set(true)
    }
    dokkaSourceSets.configureEach {
        documentedVisibilities.set(setOf(VisibilityModifier.Public, VisibilityModifier.Internal))
        sourceLink {
            localDirectory.set(project.file("src/main/java"))
            remoteUrl.set(docsRevision.map { revision ->
                URI("https://github.com/datapagan1/wifi-heatmap/blob/$revision/app/src/main/java")
            })
            remoteLineSuffix.set("#L")
        }
    }
}
