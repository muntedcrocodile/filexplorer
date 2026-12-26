// SPDX-License-Identifier: AGPL-3.0-or-later
// Packages the programs of the local terminal, built from source by the scripts in tools, as
// installer-extracted native libraries plus their assets.
plugins { alias(libs.plugins.android.library) }
val emulatorSmoke = providers.gradleProperty("filexplorerSmoke").orNull == "true"
val shellAbi = if (emulatorSmoke) "x86_64" else "arm64-v8a"
android {
    namespace = "dev.muntedcrocodile.filexplorer.shellruntime"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig { minSdk = 35; ndk { abiFilters += shellAbi } }
    packaging { jniLibs { keepDebugSymbols += "**/libfilexplorer_*.so" } }
}
val sdk = androidComponents.sdkComponents.sdkDirectory
/** Runs a build script. Each script finds out itself whether its output is still right, which takes a moment. */
fun program(name: String, about: String, script: String, folders: List<String>, vararg after: Any) = tasks.register<Exec>(name) {
    description = about
    // One after the other: the scripts share the download folder and the log.
    mustRunAfter(*after)
    workingDir(rootProject.projectDir)
    commandLine(listOf("python3") + "shell-runtime/tools/$script".split(' '))
    environment("ANDROID_HOME", sdk.get().asFile.absolutePath)
    environment("FX_SHELL_ABI", shellAbi)
    environment("FX_SHELL_BUILD", layout.buildDirectory.get().asFile.absolutePath)
    // Gradle must look at these folders again after the script replaced them.
    outputs.dirs(folders.map { layout.buildDirectory.dir(it) })
    // Without this, Gradle deletes programs that are ready, from the cache of CI or a run of the script by
    // hand, where it has not run before.
    doNotTrackState("The script checks its output itself")
}
val packaged = if (emulatorSmoke) listOf("terminfo", "fish") else listOf("terminfo", "fish", "atuin", "linux")
val buildTerminfo = program("buildTerminfo", "Compiles the description of the terminal", "build_terminfo.py", listOf("terminfo"))
// atuin takes long to compile, and the emulator test needs only a shell.
val buildPackagedFish = program("buildPackagedFish", "Builds fish and atuin for Android $shellAbi",
    if (emulatorSmoke) "build_fish.py fish" else "build_fish.py", packaged - "terminfo" - "linux", buildTerminfo)
val buildPackagedLinux = program("buildPackagedLinux", "Builds PRoot and the small Linux system for arm64",
    "build_linux.py", listOf("linux"), buildTerminfo, buildPackagedFish)
buildPackagedLinux.configure { enabled = !emulatorSmoke }
val programs = packaged.map { layout.buildDirectory.dir(it).get() }
tasks.named("preBuild").configure { dependsOn(buildTerminfo, buildPackagedFish, buildPackagedLinux) }
androidComponents.onVariants { variant ->
    for (output in programs) {
        variant.sources.jniLibs?.addStaticSourceDirectory(output.dir("jniLibs").asFile.absolutePath)
        variant.sources.assets?.addStaticSourceDirectory(output.dir("assets").asFile.absolutePath)
    }
}
// The Android plugin merges these folders without watching them. Without this, a changed program is
// left out of the next build that is not a clean one.
tasks.configureEach {
    if (name.startsWith("merge") && (name.endsWith("JniLibFolders") || name.endsWith("Assets"))) {
        inputs.files(programs).withPropertyName("packagedPrograms").withPathSensitivity(PathSensitivity.RELATIVE)
    }
}
