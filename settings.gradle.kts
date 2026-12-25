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
        // mavenCentral first: the local proxy cannot validate dl.google.com
        // certificates in this environment, and everything we need that is
        // not already cached is on Maven Central.
        mavenCentral()
        google()
        maven("https://jitpack.io") {
            content { includeGroup("com.github.nuitsjp.muse-gadget-android") }
        }
    }
}

rootProject.name = "echo-muse"
include(":app")
