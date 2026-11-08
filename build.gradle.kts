buildscript {
    configurations.classpath { resolutionStrategy.activateDependencyLocking() }
}
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
}
allprojects {
    dependencyLocking { lockAllConfigurations() }
}
