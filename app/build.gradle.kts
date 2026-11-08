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
        ndk { abiFilters += "arm64-v8a" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.resources.merges += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md")
    packaging.resources.excludes += setOf("META-INF/versions/**", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(project(":core"))
    implementation(project(":storage"))
    implementation(project(":jobs"))
    implementation(project(":editor"))
    implementation(project(":remote"))
    implementation(project(":terminal"))
    implementation(libs.kotlin.stdlib)
}
