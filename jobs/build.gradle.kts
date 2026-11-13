plugins { alias(libs.plugins.android.library) }
android {
    namespace = "dev.muntedcrocodile.filexplorer.jobs"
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
    api(project(":storage"))
    implementation(libs.kotlin.stdlib)
    implementation(libs.coroutines.core)
    testImplementation(libs.junit)
}
tasks.withType<Test>().configureEach {
    // Fault classes intentionally retain original native ownership until process exit.
    // Never clear the native singleton or turn uncertain cleanup into a successful reset.
    forkEvery = 1
    dependsOn(":storage:compileNoReplaceHost")
    inputs.file(project(":storage").layout.buildDirectory.file("native-host/libfilexplorer_storage_noreplace.so"))
    jvmArgs("-Djava.library.path=${project(":storage").layout.buildDirectory.dir("native-host").get().asFile.absolutePath}")
}
