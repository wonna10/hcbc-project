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
        // libadb-android (on-device adb for the no-computer setup) is published on JitPack.
        maven("https://jitpack.io")
    }
}
rootProject.name = "GreyOut"
include(":app")
