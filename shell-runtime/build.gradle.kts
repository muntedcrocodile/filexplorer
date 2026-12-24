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
    packaging { jniLibs { keepDebugSymbols += "**/libfilexplorer_zsh.so" } }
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
tasks.named("preBuild").configure { dependsOn(buildPackagedShell) }
androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addStaticSourceDirectory(shellOutput.get().dir("jniLibs").asFile.absolutePath)
    variant.sources.assets?.addStaticSourceDirectory(shellOutput.get().dir("assets").asFile.absolutePath)
}
