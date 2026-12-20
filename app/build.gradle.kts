import groovy.json.JsonSlurper
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val distributionCode = providers.environmentVariable("FILEXPLORER_VERSION_CODE").orNull?.toInt() ?: 1
val distributionName = providers.environmentVariable("FILEXPLORER_VERSION_NAME").orNull ?: "0.2.0-dev"
require(distributionCode in 1..2_100_000_000) { "Invalid distribution version code" }
val releaseStore = providers.environmentVariable("FILEXPLORER_SIGNING_STORE").orNull
val releaseStorePassword = providers.environmentVariable("FILEXPLORER_SIGNING_STORE_PASSWORD").orNull
val releaseAlias = providers.environmentVariable("FILEXPLORER_SIGNING_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("FILEXPLORER_SIGNING_KEY_PASSWORD").orNull
val releaseSigningReady = listOf(releaseStore, releaseStorePassword, releaseAlias, releaseKeyPassword).all { !it.isNullOrBlank() }

val emulatorSmoke = providers.gradleProperty("filexplorerSmoke").orNull == "true"
android {
    namespace = "dev.muntedcrocodile.filexplorer"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        applicationId = "dev.muntedcrocodile.filexplorer"
        minSdk = 35
        targetSdk = 37
        versionCode = distributionCode
        versionName = distributionName
        ndk { abiFilters += if (emulatorSmoke) "x86_64" else "arm64-v8a" }
    }
    if (releaseSigningReady) {
        signingConfigs.create("release") {
            storeFile = file(checkNotNull(releaseStore))
            storePassword = releaseStorePassword
            keyAlias = releaseAlias
            keyPassword = releaseKeyPassword
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("release")
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    if (emulatorSmoke) {
        buildTypes.create("smoke") {
            initWith(buildTypes.getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
        testBuildType = "smoke"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += setOf(
            "META-INF/versions/**", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA",
            "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES", "META-INF/*.kotlin_module",
            "META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties",
        )
        // The packaged shell is executed from the installer-extracted nativeLibraryDir.
        jniLibs.useLegacyPackaging = true
        jniLibs.keepDebugSymbols += "**/libfilexplorer_zsh.so"
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

// Never produce a distributable variant with the emulator ABI or test key.
if (emulatorSmoke) {
    androidComponents.beforeVariants { it.enable = it.buildType == "smoke" }
}

// Keep this in the module script. Lint crashes on applied Kotlin scripts (b/430991549).
// About reads this same index. Keep the text under assets/ so Java resource
// exclusions and collisions between identically named META-INF files cannot drop it.
val verifyRuntimeLicences by tasks.registering {
    group = "verification"
    description = "Check release runtime artifacts and bundled licence texts against the About list."
    // The emulator-only CI build disables every variant except smoke.
    val classpath = configurations.findByName("releaseRuntimeClasspath")
        ?: configurations.getByName("smokeRuntimeClasspath")
    val runtime = classpath.incoming.artifactView {
        componentFilter { it !is ProjectComponentIdentifier }
    }.artifacts.resolvedArtifacts.map { artifacts ->
        artifacts.map {
            when (val id = it.id.componentIdentifier) {
                is ModuleComponentIdentifier -> "${id.group}:${id.module}"
                else -> id.displayName
            }
        }.toSortedSet()
    }
    val index = file("src/main/assets/notices/index.json")
    val roots = listOf(
        file("src/main/assets"),
        project(":terminal").file("src/main/assets"),
        project(":shell-runtime").layout.buildDirectory.dir("zsh/assets").get().asFile,
    )
    dependsOn(":shell-runtime:buildPackagedShell")
    inputs.property("runtime", runtime)
    inputs.files(roots)
    doLast {
        val modules = mutableSetOf<String>()
        val paths = mutableSetOf<String>()
        for (entry in JsonSlurper().parse(index) as List<*>) {
            val row = entry as Map<*, *>
            val files = row["files"] as List<*>
            check(files.isNotEmpty()) { "No licence for ${row["name"]} in $index" }
            for (path in files) paths.add(path as String)
            for (module in row["modules"] as List<*>) {
                check(modules.add(module as String)) { "Duplicate licence entry for $module" }
            }
        }
        val resolved = runtime.get()
        check(resolved == modules) {
            "Update app/src/main/assets/notices/index.json and its licence texts. " +
                "Missing: ${resolved - modules}. Stale: ${modules - resolved}."
        }
        for (path in paths) {
            val asset = roots.map { it.resolve(path) }.singleOrNull { it.isFile }
            check(asset != null && asset.readText().isNotBlank()) { "Missing, duplicate or empty licence asset: $path" }
        }
        logger.lifecycle("Verified ${modules.size} runtime modules and ${paths.size} licence assets")
    }
}

tasks.named("preBuild").configure { dependsOn(verifyRuntimeLicences) }

val requireReleaseSigning by tasks.registering {
    doLast {
        check(releaseSigningReady && file(checkNotNull(releaseStore)).isFile) {
            "Release builds require all FILEXPLORER_SIGNING_* variables and the keystore"
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(requireReleaseSigning) }

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":terminal"))
    implementation(project(":shell-runtime"))
    implementation(libs.kotlin.stdlib)
    implementation(libs.coroutines.android)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.service)
    implementation(libs.commons.compress)
    implementation(libs.zip4j)
    implementation(libs.xz)
    implementation(libs.re2j)
    implementation(libs.sshj)
    implementation(libs.smbj)
    implementation(libs.bcprov)
    implementation(libs.bcpkix)
    implementation(libs.okhttp)
    implementation(libs.slf4j.nop)
    implementation(libs.sora.editor)
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation(libs.junit)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    // Real org.json for host tests (android.jar only has stubs).
    testImplementation("org.json:json:20250517")
}

// Host unit tests use OkHttp's JVM artifact.
configurations.matching { it.name.contains("UnitTest") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("com.squareup.okhttp3:okhttp")).using(module("com.squareup.okhttp3:okhttp-jvm:${libs.versions.okhttp.get()}"))
    }
}
