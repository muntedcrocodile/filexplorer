import java.util.zip.ZipFile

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
 implementation(project(":archive-codecs"))
 implementation(libs.archive.zip4j)
 implementation(libs.archive.xz)
 testImplementation(libs.junit)
 testImplementation(project(":jobs"))
}
tasks.register("resolveArchivesDependencies") {
 doLast { configurations.filter { it.isCanBeResolved && (it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath")) }.forEach { it.incoming.resolutionResult.allComponents { } } }
}
android.testOptions.unitTests.all { test -> test.doFirst { test.systemProperty("archive.test.classpath", test.classpath.asPath) } }
// Same actual Linux JNI used by storage tests; this does not execute Android code.
tasks.withType<Test>().configureEach {
 // Fault classes retain actual UNKNOWN Native owners; fork exit is not typed retirement.
 forkEvery = 1
 dependsOn(":storage:compileNoReplaceHost")
 inputs.file(project(":storage").layout.buildDirectory.file("native-host/libfilexplorer_storage_noreplace.so"))
 jvmArgs("-Djava.library.path=${project(":storage").layout.buildDirectory.dir("native-host").get().asFile.absolutePath}")
}
tasks.register("verifyArchiveCodecConvergence") {
 val graphs=listOf("debugRuntimeClasspath", "debugAndroidTestRuntimeClasspath", "debugUnitTestRuntimeClasspath").associateWith { name ->
  configurations.getByName(name).incoming.artifactView {
   attributes.attribute(org.gradle.api.artifacts.type.ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE,"android-classes-jar")
  }
 }
 dependsOn(graphs.values.map { it.files })
 inputs.files(graphs.values.map { it.files })
 doLast {
  graphs.forEach { (name,view) ->
   val configuration=configurations.getByName(name)
   val ids=configuration.incoming.resolutionResult.allComponents.map { it.id }
   check(ids.none { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier && it.group=="org.apache.commons" && it.module=="commons-compress" }) { "Original Maven Compress remains on $name" }
   val providers=view.artifacts.artifacts.filter { artifact -> ZipFile(artifact.file).use { it.getEntry("org/apache/commons/compress/archivers/sevenz/SevenZFile.class")!=null } }
   check(providers.size==1 && (providers.single().id.componentIdentifier as? org.gradle.api.artifacts.component.ProjectComponentIdentifier)?.projectPath==":archive-codecs") { "Compress provider mismatch on $name" }
   check(ids.none { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier && it.group in setOf("org.ow2.asm","org.brotli","com.github.luben") }) { "Optional compiler codec leaked to runtime" }
   println("$name: exactly one source-fork Compress provider; no original/optional runtime codecs")
  }
 }
}
