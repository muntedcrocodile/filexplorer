plugins { alias(libs.plugins.android.library) }
android {
    namespace = "dev.muntedcrocodile.filexplorer.shellruntime"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig { minSdk = 35; ndk { abiFilters += "arm64-v8a" } }
    packaging { jniLibs { keepDebugSymbols += "**/libfilexplorer_zsh.so" } }
}
val preparePackagedShell by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("python3", "shell-runtime/tools/build_interop.py")
}
tasks.named("preBuild").configure { dependsOn(preparePackagedShell) }
androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addStaticSourceDirectory("build/generated-interop-shell/jniLibs")
    variant.sources.assets?.addStaticSourceDirectory("build/generated-interop-shell/assets")
}
