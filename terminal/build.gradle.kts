// SPDX-License-Identifier: AGPL-3.0-or-later
// Terminal emulator (vendored Termux emulator/renderer, Apache-2.0), the PTY JNI
// bridge and the Android terminal view used by local and SSH sessions.
plugins { alias(libs.plugins.android.library) }
val emulatorSmoke = providers.gradleProperty("filexplorerSmoke").orNull == "true"
android {
    namespace = "dev.muntedcrocodile.filexplorer.terminal"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    ndkVersion = "29.0.14206865"
    defaultConfig {
        minSdk = 35
        ndk { abiFilters += if (emulatorSmoke) "x86_64" else "arm64-v8a" }
        consumerProguardFiles("consumer-rules.pro")
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(libs.kotlin.stdlib)
    implementation(libs.coroutines.android)
    testImplementation(libs.junit)
}
