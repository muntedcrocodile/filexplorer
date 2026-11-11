plugins { alias(libs.plugins.android.application) }

android {
    namespace = "dev.muntedcrocodile.filexplorer"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "dev.muntedcrocodile.filexplorer"
        minSdk = 35
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-foundation"
        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
        ndk { abiFilters += "arm64-v8a" }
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
}
