pluginManagement {
    // Revalidate cached artifact lookups before resolving build dependencies on CI.
    if (providers.environmentVariable("CI").isPresent) {
        gradle.startParameter.isRefreshDependencies = true
    }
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
        flatDir {
            dirs("app/libs")
        }
    }
}

rootProject.name = "dict"
include(":app")
