// SPDX-License-Identifier: AGPL-3.0-or-later
// Packages the source-built zsh (shell-runtime/tools/build_zsh.py) as an
// installer-extracted native library plus its terminfo/notice assets.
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
val shellOutput = layout.buildDirectory.dir("zsh")
val sdk = androidComponents.sdkComponents.sdkDirectory
val buildPackagedShell by tasks.registering(Exec::class) {
    description = "Builds upstream zsh + ncurses for Android $shellAbi"
    workingDir(rootProject.projectDir)
    commandLine("python3", "shell-runtime/tools/build_zsh.py")
    environment("ANDROID_HOME", sdk.get().asFile.absolutePath)
    environment("FX_SHELL_ABI", shellAbi)
    environment("FX_SHELL_BUILD", layout.buildDirectory.get().asFile.absolutePath)
    inputs.property("abi", shellAbi)
    inputs.file(sdk.map { it.file("ndk/29.0.14206865/source.properties") })
    inputs.file("tools/build_zsh.py")
    inputs.file("tools/authored_terminfo.py")
    inputs.dir("terminfo")
    outputs.dir(shellOutput)
    // Validate restored caches and unexpected extra files on every invocation.
    outputs.upToDateWhen { false }
}
val buildPackagedFish by tasks.registering(Exec::class) {
    description = "Builds fish and atuin for Android arm64"
    // One after the other: the scripts share the download folder and the log.
    mustRunAfter(buildPackagedShell)
    workingDir(rootProject.projectDir)
    commandLine("python3", "shell-runtime/tools/build_fish.py")
    environment("ANDROID_HOME", sdk.get().asFile.absolutePath)
    environment("FX_SHELL_BUILD", layout.buildDirectory.get().asFile.absolutePath)
    // The emulator build has only zsh, which the app falls back to.
    enabled = !emulatorSmoke
    // Gradle must look at these folders again after the script replaced them. The script checks them itself.
    outputs.dirs(listOf("fish", "atuin").map { layout.buildDirectory.dir(it) })
    outputs.upToDateWhen { false }
}
val buildPackagedLinux by tasks.registering(Exec::class) {
    description = "Builds PRoot and the small Linux system for arm64"
    mustRunAfter(buildPackagedShell, buildPackagedFish)
    workingDir(rootProject.projectDir)
    commandLine("python3", "shell-runtime/tools/build_linux.py")
    environment("ANDROID_HOME", sdk.get().asFile.absolutePath)
    environment("FX_SHELL_BUILD", layout.buildDirectory.get().asFile.absolutePath)
    enabled = !emulatorSmoke
    outputs.dir(layout.buildDirectory.dir("linux"))
    outputs.upToDateWhen { false }
}
val programs = if (emulatorSmoke) emptyList() else listOf("fish", "atuin", "linux").map { layout.buildDirectory.dir(it).get() }
tasks.named("preBuild").configure { dependsOn(buildPackagedShell, buildPackagedFish, buildPackagedLinux) }
androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addStaticSourceDirectory(shellOutput.get().dir("jniLibs").asFile.absolutePath)
    variant.sources.assets?.addStaticSourceDirectory(shellOutput.get().dir("assets").asFile.absolutePath)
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
