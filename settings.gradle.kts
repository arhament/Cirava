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
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Cirava"
// The backend's container image is built without the Android SDK (infra/cloud/Dockerfile):
// with CIRAVA_BACKEND_ONLY=true the Android module is left out of the build entirely.
if (System.getenv("CIRAVA_BACKEND_ONLY") != "true") include(":app")
include(":shared")
include(":backend")
