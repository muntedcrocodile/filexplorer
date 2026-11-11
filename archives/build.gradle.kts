plugins { alias(libs.plugins.android.library) }
android {
 namespace = "dev.muntedcrocodile.filexplorer.archives"
 compileSdk = 37
 buildToolsVersion = "36.0.0"
 defaultConfig { minSdk = 35; testInstrumentationRunner = "android.test.InstrumentationTestRunner"; consumerProguardFiles("consumer-rules.pro") }
 useLibrary("android.test.runner"); useLibrary("android.test.base")
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 packaging.resources.merges += setOf("META-INF/LICENSE.txt", "META-INF/NOTICE.txt")
 packaging.resources.excludes += setOf("META-INF/versions/**", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
 api(project(":storage"))
 implementation(libs.kotlin.stdlib)
 implementation(libs.coroutines.core)
 implementation(libs.archive.compress)
 implementation(libs.archive.zip4j)
 implementation(libs.archive.xz)
 testImplementation(libs.junit)
}
tasks.register("resolveArchivesDependencies") {
 doLast { configurations.filter { it.isCanBeResolved && (it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath")) }.forEach { it.incoming.resolutionResult.allComponents { } } }
}
android.testOptions.unitTests.all { test -> test.doFirst { test.systemProperty("archive.test.classpath", test.classpath.asPath) } }
