import java.io.File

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
    packaging.resources.merges += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md")
    packaging.resources.excludes += setOf("META-INF/versions/**", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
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
    environment("FILEXPLORER_FIXTURE_STATE", System.getenv("FILEXPLORER_FIXTURE_STATE") ?: "")
    systemProperty("filexplorer.host.owner", providers.gradleProperty("terminalHostOwner").orNull ?: "false")
    val hostRoot = if (providers.gradleProperty("terminalHostVariant").orNull == "interop") "interop-host" else "production-host"
    val storageHost = project(":storage").layout.buildDirectory.dir("native-host")
    dependsOn(":storage:compileNoReplaceHost")
    inputs.file(storageHost.map { it.file("libfilexplorer_storage_noreplace.so") })
    jvmArgs("-Djava.library.path=${storageHost.get().asFile.absolutePath}${File.pathSeparator}${project.layout.buildDirectory.dir(hostRoot).get().asFile.absolutePath}")
    systemProperty("filexplorer.host.fixture", project.layout.buildDirectory.dir(hostRoot).get().asFile.absolutePath)
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    api(project(":core"))
    implementation(project(":shell-runtime"))
    implementation(project(":remote"))
    implementation(libs.kotlin.stdlib)
    implementation(libs.coroutines.android)
    testImplementation(project(":workspace"))
    testImplementation(libs.junit)
    androidTestImplementation(libs.junit)
}

// Existing audited remote graph: host tests only need OkHttp's JVM variant.
configurations.matching { it.name.contains("UnitTest") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("com.squareup.okhttp3:okhttp")).using(module("com.squareup.okhttp3:okhttp-jvm:5.5.1"))
    }
}

// Resolve only this module's reviewed classpaths when updating the SSH project edge;
// no app build, suite, lint or AndroidTest APK packaging is implied.
tasks.register("resolveSshTerminalDependencies") {
    doLast {
        configurations.filter { it.isCanBeResolved &&
            (it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath"))
        }.forEach { it.incoming.resolutionResult.allComponents { } }
    }
}
