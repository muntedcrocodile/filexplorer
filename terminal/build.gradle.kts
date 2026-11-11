plugins { alias(libs.plugins.android.library) }

android {
    namespace = "dev.muntedcrocodile.filexplorer.terminal"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    ndkVersion = "29.0.14206865"
    useLibrary("android.test.runner")
    useLibrary("android.test.base")
    defaultConfig {
        minSdk = 35
        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
        ndk { abiFilters += "arm64-v8a" }
        consumerProguardFiles("consumer-rules.pro")
    }
    // The terminal test APK must exercise the same installer extraction strategy.
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/libfilexplorer_zsh.so" } }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty("filexplorer.host.owner", providers.gradleProperty("terminalHostOwner").orNull ?: "false")
    val hostRoot = if (providers.gradleProperty("terminalHostVariant").orNull == "interop") "interop-host" else "production-host"
    jvmArgs("-Djava.library.path=${project.layout.buildDirectory.dir(hostRoot).get().asFile.absolutePath}")
    systemProperty("filexplorer.host.fixture", project.layout.buildDirectory.dir(hostRoot).get().asFile.absolutePath)
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    api(project(":core"))
    implementation(project(":shell-runtime"))
    implementation(libs.kotlin.stdlib)
    implementation(libs.coroutines.android)
    testImplementation(project(":workspace"))
    testImplementation(libs.junit)
    androidTestImplementation(libs.junit)
}
