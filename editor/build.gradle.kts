plugins { alias(libs.plugins.android.library) }
android {
    namespace = "dev.muntedcrocodile.filexplorer.editor"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig { minSdk = 35; testInstrumentationRunner = "android.test.InstrumentationTestRunner" }
    useLibrary("android.test.runner")
    useLibrary("android.test.base")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    api(project(":core"))
    implementation(libs.kotlin.stdlib)
    implementation(libs.coroutines.core)
    implementation(libs.re2j)
    testImplementation(project(":jobs"))
    testImplementation(project(":storage"))
    androidTestImplementation(project(":jobs"))
    androidTestImplementation(project(":storage"))
    testImplementation(libs.junit)
}
