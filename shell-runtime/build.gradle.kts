// Packages the source-built zsh (shell-runtime/tools/build_zsh.py) as an
// installer-extracted native library plus its terminfo/notice assets.
plugins { alias(libs.plugins.android.library) }
android {
    namespace = "dev.muntedcrocodile.filexplorer.shellruntime"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig { minSdk = 35; ndk { abiFilters += "arm64-v8a" } }
    packaging { jniLibs { keepDebugSymbols += "**/libfilexplorer_zsh.so" } }
}
val buildPackagedShell by tasks.registering(Exec::class) {
    description = "Builds upstream zsh + ncurses for Android arm64"
    workingDir(rootProject.projectDir)
    commandLine("python3", "shell-runtime/tools/build_zsh.py")
    inputs.file("tools/build_zsh.py")
    inputs.file("tools/authored_terminfo.py")
    inputs.dir("terminfo")
    outputs.dir(layout.buildDirectory.dir("zsh/jniLibs"))
    outputs.dir(layout.buildDirectory.dir("zsh/assets"))
}
tasks.named("preBuild").configure { dependsOn(buildPackagedShell) }
androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addStaticSourceDirectory("build/zsh/jniLibs")
    variant.sources.assets?.addStaticSourceDirectory("build/zsh/assets")
}
