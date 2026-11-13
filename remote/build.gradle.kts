plugins { alias(libs.plugins.android.library) }
android {
    namespace = "dev.muntedcrocodile.filexplorer.remote"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig {
        minSdk = 35
        consumerProguardFiles("consumer-rules.pro")
    }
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
    implementation("com.hierynomus:smbj:0.15.0")
    implementation("org.slf4j:slf4j-api:2.0.20")
    // Override SSHJ's historical defaults; lock the complete crypto set together.
    implementation("org.bouncycastle:bcprov-jdk18on:1.86")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.86")
    implementation("org.bouncycastle:bcutil-jdk18on:1.86")
    // Gradle selects okhttp-android for production; host tests substitute only the JVM variant.
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.squareup.okio:okio:3.18.1")
    testImplementation(libs.junit)
    // SMBJ declares this runtime-only; the compiled Android acceptance test imports @Handler.
    androidTestImplementation("net.engio:mbassador:1.3.2")
    testRuntimeOnly("org.slf4j:slf4j-nop:2.0.20")
}
configurations.matching { it.name.contains("UnitTest") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("com.squareup.okhttp3:okhttp")).using(module("com.squareup.okhttp3:okhttp-jvm:5.5.1"))
    }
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
// Actual native journal/member binding in host custody tests, never Android execution.
tasks.withType<Test>().configureEach {
    dependsOn(":storage:compileNoReplaceHost")
    inputs.file(project(":storage").layout.buildDirectory.file("native-host/libfilexplorer_storage_noreplace.so"))
    jvmArgs("-Djava.library.path=${project(":storage").layout.buildDirectory.dir("native-host").get().asFile.absolutePath}")
}
