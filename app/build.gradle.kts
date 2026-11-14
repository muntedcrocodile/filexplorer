plugins { alias(libs.plugins.android.application) }

val distributionCode = providers.environmentVariable("FILEXPLORER_VERSION_CODE").orNull?.toInt() ?: 1
val distributionName = providers.environmentVariable("FILEXPLORER_VERSION_NAME").orNull ?: "0.1.0-foundation"
require(distributionCode in 1..2_100_000_000) { "Invalid distribution version code" }
val releaseStore = providers.environmentVariable("FILEXPLORER_SIGNING_STORE").orNull
val releaseStorePassword = providers.environmentVariable("FILEXPLORER_SIGNING_STORE_PASSWORD").orNull
val releaseAlias = providers.environmentVariable("FILEXPLORER_SIGNING_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("FILEXPLORER_SIGNING_KEY_PASSWORD").orNull
val releaseSigningReady = listOf(releaseStore, releaseStorePassword, releaseAlias, releaseKeyPassword).all { !it.isNullOrBlank() }
val releaseInstrumentation = providers.gradleProperty("filexplorerReleaseAndroidTest")
    .map { it.toBooleanStrict() }.getOrElse(false)
check(!releaseInstrumentation || releaseSigningReady) {
    "Release instrumentation requires the original private release signing configuration"
}

android {
    namespace = "dev.muntedcrocodile.filexplorer"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    // Keep ordinary debug tooling unchanged. Acceptance artifacts must target the
    // real release variant and inherit its original private signing identity.
    if (releaseInstrumentation) testBuildType = "release"
    defaultConfig {
        applicationId = "dev.muntedcrocodile.filexplorer"
        minSdk = 35
        targetSdk = 37
        versionCode = distributionCode
        versionName = distributionName
        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
        ndk { abiFilters += "arm64-v8a" }
    }
    if (releaseSigningReady) {
        signingConfigs.create("privateRelease") {
            storeFile = file(checkNotNull(releaseStore))
            storePassword = releaseStorePassword
            keyAlias = releaseAlias
            keyPassword = releaseKeyPassword
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("privateRelease")
    }
    useLibrary("android.test.runner")
    useLibrary("android.test.base")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.resources.merges += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md", "META-INF/LICENSE.txt", "META-INF/NOTICE.txt")
    // The default service merge wins over excludes. Keep only the reviewed merge
    // entries so the unused global smbfs provider can actually be excluded.
    packaging.resources.merges.remove("/META-INF/services/**")
    packaging.resources.merges.remove("META-INF/services/**")
    packaging.resources.merges += setOf(
        "META-INF/services/java.security.Provider",
        "META-INF/services/kotlinx.coroutines.CoroutineExceptionHandler",
        "META-INF/services/kotlinx.coroutines.internal.MainDispatcherFactory",
    )
    packaging.resources.excludes += setOf("META-INF/versions/**", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
    // SMB connections use the profile adapter, not automatic global smbfs discovery.
    packaging.resources.excludes += "META-INF/services/java.nio.file.spi.FileSystemProvider"
    // Execute the source-built shell from the installer-owned nativeLibraryDir.
    packaging.jniLibs.useLegacyPackaging = true
    packaging.jniLibs.keepDebugSymbols += "**/libfilexplorer_zsh.so"
}
val requirePrivateReleaseSigning by tasks.registering {
    doLast {
        check(releaseSigningReady && file(checkNotNull(releaseStore)).isFile) {
            "Release requires all FILEXPLORER_SIGNING_* variables and the actual private keystore"
        }
    }
}
tasks.matching { it.name in setOf("preReleaseBuild", "preReleaseAndroidTestBuild") }
    .configureEach { dependsOn(requirePrivateReleaseSigning) }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(project(":core"))
    implementation(project(":storage"))
    implementation(project(":jobs"))
    implementation(project(":editor"))
    implementation(project(":search"))
    implementation(project(":remote"))
    implementation(project(":connections"))
    implementation(project(":workspace"))
    implementation(project(":archives"))
    implementation(project(":terminal"))
    implementation(libs.kotlin.stdlib)
    implementation(libs.coroutines.core)
    testImplementation(libs.junit)
    testImplementation("com.squareup.okhttp3:okhttp:5.5.1")
    testImplementation("com.squareup.okio:okio:3.18.1")
}

configurations.matching { it.name.contains("UnitTest") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("com.squareup.okhttp3:okhttp")).using(module("com.squareup.okhttp3:okhttp-jvm:5.5.1"))
    }
}

// Host-only JNI for actual private-gate/storage regressions, never Android execution.
tasks.withType<Test>().configureEach {
    // Fault-injection classes intentionally retain process-wide root claims after
    // unknown cleanup. Only ending that test process clears its logical custody;
    // a following class must not reset/force-release it to acquire a new root.
    forkEvery = 1
    dependsOn(":storage:compileNoReplaceHost")
    jvmArgs("-Djava.library.path=${project(":storage").layout.buildDirectory.dir("native-host").get().asFile.absolutePath}")
}
