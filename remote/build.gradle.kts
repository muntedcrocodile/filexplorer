plugins { alias(libs.plugins.android.library) }
android {
    namespace = "dev.muntedcrocodile.filexplorer.remote"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig { minSdk = 35 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Host integration tests use only the pure storage facade/SPI, never Android stubs.
    testOptions.unitTests.all {
        it.environment("FILEXPLORER_FIXTURE_STATE", System.getenv("FILEXPLORER_FIXTURE_STATE") ?: "")
    }
    defaultConfig { testInstrumentationRunner = "android.test.InstrumentationTestRunner" }
    useLibrary("android.test.runner")
    useLibrary("android.test.base")
    packaging.resources.excludes += setOf("META-INF/versions/**", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
    packaging.resources.merges += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md")
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    api(project(":storage"))
    implementation(libs.kotlin.stdlib)
    implementation(libs.coroutines.core)
    implementation("com.hierynomus:sshj:0.41.2")
    implementation("org.slf4j:slf4j-api:2.0.20")
    // Override SSHJ's historical defaults; lock the complete crypto set together.
    implementation("org.bouncycastle:bcprov-jdk18on:1.86")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.86")
    implementation("org.bouncycastle:bcutil-jdk18on:1.86")
    testImplementation(libs.junit)
    testRuntimeOnly("org.slf4j:slf4j-nop:2.0.20")
}
tasks.register("resolveRemoteDependencies") {
    description = "Resolve every remote configuration when updating reviewed dependency locks."
    doLast {
        // AGP also exposes tool/internal configurations that lack a consumable artifact type.
        configurations.filter { it.isCanBeResolved &&
            (it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath"))
        }.forEach { it.incoming.resolutionResult.allComponents { } }
    }
}
