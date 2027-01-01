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

rootProject.name = "two-pass-dictation"
include(":two-pass-dictation")
if (providers.gradleProperty("withModelStore").orNull == "true") include(":model-store")
if (file("app/build.gradle.kts").isFile) include(":app")
if (providers.gradleProperty("withNano").orNull == "true") include(":nano")
