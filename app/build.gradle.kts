// SPDX-License-Identifier: AGPL-3.0-or-later
import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.ScopedArtifacts
import dev.muntedcrocodile.filexplorer.buildlogic.StripBouncyCastle
import dev.muntedcrocodile.filexplorer.buildlogic.StripSoraNumbers
import dev.muntedcrocodile.filexplorer.buildlogic.VerifySoraNumbers
import groovy.json.JsonSlurper
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val releaseStore = providers.environmentVariable("FILEXPLORER_SIGNING_STORE").orNull
val releaseStorePassword = providers.environmentVariable("FILEXPLORER_SIGNING_STORE_PASSWORD").orNull
val releaseAlias = providers.environmentVariable("FILEXPLORER_SIGNING_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("FILEXPLORER_SIGNING_KEY_PASSWORD").orNull
val releaseSigningReady = listOf(releaseStore, releaseStorePassword, releaseAlias, releaseKeyPassword).all { !it.isNullOrBlank() }

val emulatorSmoke = providers.gradleProperty("filexplorerSmoke").orNull == "true"

// For people who sign the APK themselves, such as F-Droid. Release builds need a key unless this is set.
val unsignedRelease = providers.gradleProperty("unsignedRelease").orNull == "true"
require(!unsignedRelease || listOf(releaseStore, releaseStorePassword, releaseAlias, releaseKeyPassword).all { it == null }) {
    "-PunsignedRelease=true cannot be combined with FILEXPLORER_SIGNING_* variables. Unset them or drop the property"
}
android {
    namespace = "dev.muntedcrocodile.filexplorer"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    // Packaging strips native libraries with this NDK. Without it the plugin looks for its own
    // default version and, if that is missing, packages them unstripped with only a warning.
    ndkVersion = "29.0.14206865"
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        applicationId = "dev.muntedcrocodile.filexplorer"
        minSdk = 35
        // Android 17 blocks local network servers for apps that target 37, unless they ask for
        // ACCESS_LOCAL_NETWORK. The change that asks for it also raises this to 37.
        targetSdk = 36
        // tools/ci and F-Droid read these two lines as text, so keep them literal.
        versionCode = 1001000
        versionName = "1.0.1"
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
        getByName("debug") { versionNameSuffix = "-dev" }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    if (emulatorSmoke) {
        buildTypes.create("smoke") {
            initWith(buildTypes.getByName("release"))
            proguardFiles("src/smoke/proguard-rules.pro")
            testProguardFiles("src/androidTest/smoke-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
        testBuildType = "smoke"
    }
    buildFeatures { compose = true }
    // The plugin's dependency list is encrypted for Google Play, so nobody else can read it.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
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
        jniLibs.keepDebugSymbols += listOf("fish", "atuin", "proot", "proot_loader").map { "**/libfilexplorer_$it.so" }
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

// JDK 17 chooses its native filesystem encoding at JVM startup.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    environment("LC_ALL", "C.UTF-8")
}

// Never produce a distributable variant with the emulator ABI or test key.
if (emulatorSmoke) {
    androidComponents.beforeVariants { it.enable = it.buildType == "smoke" }
}

// Keep this in the module script. Lint crashes on applied Kotlin scripts (b/430991549).
// About reads this same index. Keep the text under assets/ so Java resource
// exclusions and collisions between identically named META-INF files cannot drop it.
// All enabled APK variants share the same index. An entry used only in debug is still current.
val apkRuntimeModules = objects.setProperty(String::class.java)
androidComponents.onVariants { variant ->
    val modules = variant.runtimeConfiguration.incoming.artifactView {
        componentFilter { it !is ProjectComponentIdentifier }
    }.artifacts.resolvedArtifacts.map { artifacts ->
        artifacts.map {
            when (val id = it.id.componentIdentifier) {
                is ModuleComponentIdentifier -> "${id.group}:${id.module}"
                else -> id.displayName
            }
        }
    }
    apkRuntimeModules.addAll(modules)
}

// Licences of the libraries, of the Rust crates and of the packages in the Linux system. A task of its own
// only because it runs a program. verifyRuntimeLicences makes sure that every library has an entry.
val checkLicences by tasks.registering(Exec::class) {
    description = "Check that the licences of everything in the APK go together."
    dependsOn(":shell-runtime:buildPackagedFish", ":shell-runtime:buildPackagedLinux")
    val programs = project(":shell-runtime").layout.buildDirectory.get().asFile
    commandLine("python3", rootProject.file("tools/ci/check_licences.py"))
    args("--fish", programs.resolve("fish/assets/filexplorer-fish/notices/fish-crates.txt"))
    // The emulator build has fish only.
    if (!emulatorSmoke) {
        args("--atuin", programs.resolve("atuin/assets/filexplorer-atuin/notices/atuin-crates.txt"))
        args("--linux", programs.resolve("linux/assets/filexplorer-linux/system.tar"))
    }
}

val verifyRuntimeLicences by tasks.registering {
    group = "verification"
    description = "Check runtime artifacts and bundled licence texts against the About list."
    val index = file("src/main/assets/notices/index.json")
    val roots = listOf(
        file("src/main/assets"),
        project(":terminal").file("src/main/assets"),
    ) + listOf("terminfo", "fish", "atuin", "linux").map { project(":shell-runtime").layout.buildDirectory.dir("$it/assets").get().asFile }
    dependsOn(checkLicences, ":shell-runtime:buildTerminfo", ":shell-runtime:buildPackagedFish", ":shell-runtime:buildPackagedLinux")
    inputs.property("runtime", apkRuntimeModules)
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
        val resolved = apkRuntimeModules.get().toSortedSet()
        val missing = resolved - modules
        // The smoke-only build cannot see entries used by the disabled debug and release variants.
        val stale = if (emulatorSmoke) emptySet() else modules - resolved
        check(missing.isEmpty() && stale.isEmpty()) {
            "Update app/src/main/assets/notices/index.json and its licence texts. " +
                "Missing: $missing. Stale: $stale. See docs/development.md, \"Licences of packages\"."
        }
        for (path in paths) {
            // The emulator build has fish only.
            if (emulatorSmoke && listOf("atuin", "linux").any { path.startsWith("filexplorer-$it/") }) continue
            val asset = roots.map { it.resolve(path) }.singleOrNull { it.isFile }
            check(asset != null && asset.readText().isNotBlank()) { "Missing, duplicate or empty licence asset: $path" }
        }
        logger.lifecycle("Verified ${resolved.size} runtime modules and ${paths.size} licence assets")
    }
}

tasks.named("preBuild").configure { dependsOn(verifyRuntimeLicences) }

val requireReleaseSigning by tasks.registering {
    doLast {
        check(unsignedRelease || (releaseSigningReady && file(checkNotNull(releaseStore)).isFile)) {
            "Release builds require all FILEXPLORER_SIGNING_* variables and the keystore. " +
                "To build an unsigned APK on purpose, use -PunsignedRelease=true"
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
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.junit)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    // Real org.json for host tests (android.jar only has stubs).
    testImplementation(libs.org.json)
}

// Host unit tests use OkHttp's JVM artifact.
configurations.matching { it.name.contains("UnitTest") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("com.squareup.okhttp3:okhttp")).using(module("com.squareup.okhttp3:okhttp-jvm:${libs.versions.okhttp.get()}"))
    }
}

// Sora Editor without its Numbers class. Ours is src/main/java/io/github/rosemoe/sora/util/Numbers.java.
// Every compile and runtime class path asks for AARs that have been through StripSoraNumbers,
// so unit tests, debug builds and R8 all see the same library.
val soraNumbersStripped = Attribute.of("dev.muntedcrocodile.filexplorer.sora-numbers-stripped", Boolean::class.javaObjectType)
dependencies {
    attributesSchema { attribute(soraNumbersStripped) }
    artifactTypes.maybeCreate("aar").attributes.attribute(soraNumbersStripped, false)
    registerTransform(StripSoraNumbers::class) {
        from.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "aar").attribute(soraNumbersStripped, false)
        to.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "aar").attribute(soraNumbersStripped, true)
        parameters { aarName.set("editor-${libs.versions.sora.editor.get()}.aar") }
    }
}
configurations.matching { it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath") }.configureEach {
    attributes { attribute(soraNumbersStripped, true) }
}

// Bouncy Castle without the classes in buildSrc/src/main/resources/bouncy-castle-removed.txt.
// The rule gives the downloaded library a type of its own, and StripBouncyCastle is the only way from
// that type to "jar". Android's own steps for jars start from "jar", so every compile and runtime class
// path, the unit tests, D8 and R8 can only get the changed library. The attribute that Sora uses would
// not work here: it would also mark the jars of :terminal and :shell-runtime, which no step then accepts.
val downloadedBouncyCastle = "downloaded-bouncy-castle"
dependencies {
    components {
        withModule("org.bouncycastle:bcprov-jdk18on") {
            allVariants {
                attributes { attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, downloadedBouncyCastle) }
            }
        }
    }
    registerTransform(StripBouncyCastle::class) {
        from.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, downloadedBouncyCastle)
        to.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, ArtifactTypeDefinition.JAR_TYPE)
    }
}

androidComponents.onVariants { variant ->
    val name = variant.name.replaceFirstChar { it.uppercase() }
    val verifySoraNumbers = tasks.register<VerifySoraNumbers>("verify${name}SoraNumbers") {
        group = "verification"
        description = "Check that the ${variant.name} APK gets FileXplorer's Numbers class and not Sora Editor's."
        report.set(layout.buildDirectory.file("reports/sora-numbers/${variant.name}.txt"))
    }
    variant.artifacts.forScope(ScopedArtifacts.Scope.ALL).use(verifySoraNumbers)
        .toGet(ScopedArtifact.CLASSES, VerifySoraNumbers::getJars, VerifySoraNumbers::getDirectories)
    val apks = variant.artifacts.get(SingleArtifact.APK)
    val verifyBouncyCastle = tasks.register<Exec>("verify${name}BouncyCastle") {
        group = "verification"
        description = "Check that the ${variant.name} APK has none of the removed parts of Bouncy Castle."
        inputs.dir(apks)
        commandLine("python3", rootProject.file("tools/ci/verify_bouncy_castle.py"))
        argumentProviders.add(CommandLineArgumentProvider { listOf(apks.get().asFile.path) })
    }
    tasks.matching { it.name == "assemble$name" }.configureEach { dependsOn(verifySoraNumbers, verifyBouncyCastle) }
}
