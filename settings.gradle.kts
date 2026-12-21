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
rootProject.name = "labmaster"
include(":app")
// POSIL client for the terminal's card readers and printer (vendored from total3-apps, GPL-3.0).
include(":posil")
