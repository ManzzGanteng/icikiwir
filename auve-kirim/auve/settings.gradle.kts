pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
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

rootProject.name = "AUVE"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

include(
    ":app",
    ":core",
    ":core-ui",
    ":core-network",
    ":core-database",
    ":core-player",
    ":feature-home",
    ":feature-search",
    ":feature-library",
    ":feature-player",
    ":feature-profile",
    ":feature-settings",
    ":feature-frame",
)
