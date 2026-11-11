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
// Opt-in packaging experiment; production app and system-shell default unchanged.
if (providers.gradleProperty("shellCandidate").orNull == "true") include(":shell-candidate")
