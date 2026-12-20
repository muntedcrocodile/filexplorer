// SPDX-License-Identifier: AGPL-3.0-or-later
import groovy.json.JsonSlurper
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

// About reads this same index. Keep the text under assets/ so Java resource
// exclusions and collisions between identically named META-INF files cannot drop it.
val verifyRuntimeLicences by tasks.registering {
    group = "verification"
    description = "Check release runtime artifacts and bundled licence texts against the About list."
    // The emulator-only CI build disables every variant except smoke.
    val classpath = configurations.findByName("releaseRuntimeClasspath")
        ?: configurations.getByName("smokeRuntimeClasspath")
    val runtime = classpath.incoming.artifactView {
        componentFilter { it !is ProjectComponentIdentifier }
    }.artifacts.resolvedArtifacts.map { artifacts ->
        artifacts.map {
            when (val id = it.id.componentIdentifier) {
                is ModuleComponentIdentifier -> "${id.group}:${id.module}"
                else -> id.displayName
            }
        }.toSortedSet()
    }
    val index = file("src/main/assets/notices/index.json")
    val roots = listOf(
        file("src/main/assets"),
        project(":terminal").file("src/main/assets"),
        project(":shell-runtime").layout.buildDirectory.dir("zsh/assets").get().asFile,
    )
    dependsOn(":shell-runtime:buildPackagedShell")
    inputs.property("runtime", runtime)
    inputs.files(roots)
    doLast {
        val modules = mutableSetOf<String>()
        val paths = mutableSetOf<String>()
        for (entry in JsonSlurper().parse(index) as List<*>) {
            val row = entry as Map<*, *>
            val files = row["files"] as List<*>
            check(files.isNotEmpty()) { "No licence for ${row["name"]} in $index" }
            for (path in files) paths.add(path as String)
            for (module in row["modules"] as List<*>) {
                check(modules.add(module as String)) { "Duplicate licence entry for $module" }
            }
        }
        val resolved = runtime.get()
        check(resolved == modules) {
            "Update app/src/main/assets/notices/index.json and its licence texts. " +
                "Missing: ${resolved - modules}. Stale: ${modules - resolved}."
        }
        for (path in paths) {
            val asset = roots.map { it.resolve(path) }.singleOrNull { it.isFile }
            check(asset != null && asset.readText().isNotBlank()) { "Missing, duplicate or empty licence asset: $path" }
        }
        logger.lifecycle("Verified ${modules.size} runtime modules and ${paths.size} licence assets")
    }
}

tasks.named("preBuild").configure { dependsOn(verifyRuntimeLicences) }
