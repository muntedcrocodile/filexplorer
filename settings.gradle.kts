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
include(":archive-codecs")
include(":shell-runtime")
// Preserved evaluation fixture is opt-in; production native7 packaging is :shell-runtime.
if (providers.gradleProperty("shellCandidate").orNull == "true") include(":shell-candidate")
