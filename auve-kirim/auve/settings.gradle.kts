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
        maven("https://jitpack.io") {
            content {
                includeGroup("com.github.MetrolistGroup.quackjs")
            }
        }
    }
}

rootProject.name = "AUVE"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

includeBuild("third_party/innertubex") {
    dependencySubstitution {
        substitute(module("com.auve.vendor:innertubex")).using(project(":"))
    }
}

include(
    ":app",
    ":core",
    ":core-ui",
    ":core-network",
    ":core-database",
    ":core-player",
    ":core-auveapi",
    ":feature-home",
    ":feature-search",
    ":feature-library",
    ":feature-player",
    ":feature-profile",
    ":feature-settings",
    ":feature-frame",
)
