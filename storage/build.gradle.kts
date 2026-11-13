plugins { alias(libs.plugins.android.library) }
android {
    namespace = "dev.muntedcrocodile.filexplorer.storage"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    ndkVersion = "29.0.14206865"
    defaultConfig {
        minSdk = 35; testInstrumentationRunner = "android.test.InstrumentationTestRunner"
        ndk { abiFilters += "arm64-v8a" }
        consumerProguardFiles("consumer-rules.pro")
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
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
    testImplementation(libs.junit)
}

// Real Linux JNI/primitive for storage host regressions. No Android executable is run.
val compileNoReplaceHost by tasks.registering(Exec::class) {
    inputs.files(fileTree("src/main/cpp"), fileTree("src/test/cpp"), file("tools/build-noreplace-host.sh"))
    outputs.files(layout.buildDirectory.file("native-host/libfilexplorer_storage_noreplace.so"), layout.buildDirectory.file("native-host/rename-noreplace-host"))
    commandLine("/bin/bash", file("tools/build-noreplace-host.sh"), layout.buildDirectory.dir("native-host").get().asFile, System.getProperty("java.home"))
}
tasks.withType<Test>().configureEach {
    dependsOn(compileNoReplaceHost)
    inputs.file(layout.buildDirectory.file("native-host/libfilexplorer_storage_noreplace.so"))
    jvmArgs("-Djava.library.path=${layout.buildDirectory.dir("native-host").get().asFile.absolutePath}")
}
