plugins { alias(libs.plugins.android.library) }
android {
 namespace = "dev.muntedcrocodile.filexplorer.connections"
 compileSdk = 37
 buildToolsVersion = "36.0.0"
 defaultConfig { minSdk = 35; testInstrumentationRunner = "android.test.InstrumentationTestRunner" }
 useLibrary("android.test.runner"); useLibrary("android.test.base")
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 packaging.resources.merges += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md")
 packaging.resources.excludes += setOf("META-INF/versions/**", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
 api(project(":remote"))
 implementation(libs.kotlin.stdlib)
 implementation(libs.coroutines.core)
 implementation("org.slf4j:slf4j-api:2.0.20")
 testImplementation(libs.junit)
 testRuntimeOnly("org.slf4j:slf4j-nop:2.0.20")
}
configurations.matching { it.name.contains("UnitTest") }.configureEach {
 resolutionStrategy.dependencySubstitution {
  substitute(module("com.squareup.okhttp3:okhttp")).using(module("com.squareup.okhttp3:okhttp-jvm:5.5.1"))
 }
}
tasks.register("resolveConnectionsDependencies") {
 doLast { configurations.filter { it.isCanBeResolved && (it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath")) }.forEach { it.incoming.resolutionResult.allComponents { } } }
}
// Actual Linux native member/channel regressions; no Android target execution.
tasks.withType<Test>().configureEach {
 dependsOn(":storage:compileNoReplaceHost")
 jvmArgs("-Djava.library.path=${project(":storage").layout.buildDirectory.dir("native-host").get().asFile.absolutePath}")
}
