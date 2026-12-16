// Revalidate cached artifact lookups on CI before resolving build dependencies.
if (providers.environmentVariable("CI").isPresent) {
    gradle.startParameter.isRefreshDependencies = true
}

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
        flatDir {
            dirs("app/libs")
        }
    }
}

rootProject.name = "dict"
include(":app")
