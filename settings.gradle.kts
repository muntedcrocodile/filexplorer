pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "FileXplorer"
include(":core", ":app", ":storage", ":terminal", ":jobs", ":remote", ":editor", ":search", ":workspace")

include(":connections")

include(":archives")
