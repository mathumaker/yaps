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

rootProject.name = "YAPS"

include(":app")
include(":core:model")
include(":core:designsystem")
include(":core:storage")
include(":core:native-cv")
include(":core:pdf")
include(":core:pipeline")
include(":core:link")
include(":desktop")
include(":desktop:engine")
