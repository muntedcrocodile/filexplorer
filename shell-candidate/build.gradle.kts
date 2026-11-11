plugins { alias(libs.plugins.android.application) }
android {
    namespace = "dev.muntedcrocodile.filexplorer.candidate"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    ndkVersion = "29.0.14206865"
    useLibrary("android.test.runner")
    useLibrary("android.test.base")
    defaultConfig {
        applicationId = "dev.muntedcrocodile.filexplorer.shellcandidate"
        minSdk = 35
        targetSdk = 37
        versionCode = 1
        versionName = "native6-packaging-candidate"
        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
        ndk { abiFilters += "arm64-v8a" }
    }
    sourceSets["main"].jniLibs.srcDir(file("build/candidate/jniLibs"))
    sourceSets["main"].assets.srcDir(file("build/candidate/assets"))
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/libfilexplorer_zsh_candidate.so" } }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
val prepareShellCandidate by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("python3", "shell-candidate/tools/build.py")
    // Deliberately verify/rebuild through the script; never consume an opaque prebuilt.
}
tasks.named("preBuild").configure { dependsOn(prepareShellCandidate) }
// Java-only candidate: do not package AGP's automatic Kotlin runtime dependency.
configurations.configureEach {
    // Restrict APK/Java classpaths only. Lint itself requires its Kotlin runtime.
    if (name.endsWith("CompileClasspath") || name.endsWith("RuntimeClasspath")) {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
        exclude(group = "org.jetbrains", module = "annotations")
    }
}
