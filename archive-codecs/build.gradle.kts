plugins { `java-library` }
group = "dev.muntedcrocodile.filexplorer"
version = "1.28.0-filexplorer-budget1"
java { toolchain { languageVersion.set(JavaLanguageVersion.of(17)) } }
tasks.withType<JavaCompile>().configureEach { options.release.set(8); options.encoding = "UTF-8" }
sourceSets.main {
 java.srcDir("upstream")
 java.exclude("META-INF/**")
 resources.srcDir("upstream")
 resources.include("META-INF/LICENSE.txt", "META-INF/NOTICE.txt")
}
dependencies {
 api(libs.archive.io)
 api(libs.archive.lang)
 api(libs.archive.codec)
 api(libs.archive.xz)
 // Exact upstream optional compiler graph, never runtime/native packaging.
 compileOnly(libs.archive.asm)
 compileOnly(libs.archive.brotli)
 compileOnly(libs.archive.zstd)
 testImplementation(libs.junit)
}
tasks.withType<AbstractArchiveTask>().configureEach { isPreserveFileTimestamps = false; isReproducibleFileOrder = true }
tasks.register("resolveCodecDependencies") {
 doLast { configurations.filter { it.isCanBeResolved }.forEach { it.incoming.resolutionResult.allComponents { } } }
}
sourceSets.test { resources.srcDir("../archives/src/test/resources") }

tasks.jar { manifest { attributes("Implementation-Title" to "FileXplorer strict Commons Compress source fork", "Implementation-Version" to project.version) } }
