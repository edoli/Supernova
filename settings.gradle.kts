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

rootProject.name = "Supernova"
include(":app")
include(":agent")
include(":baselineprofile")

// The offline OCR benchmark is independent of the launcher and agent APKs.
if (providers.gradleProperty("ocrLab").isPresent) {
    include(":ocrLab")
    project(":ocrLab").projectDir = file("tools/agent/ocrLab")
}
