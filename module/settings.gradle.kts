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
        // Xposed API (de.robv.android.xposed:api:82) is published here.
        maven { url = uri("https://api.xposed.info/") }
    }
}
rootProject.name = "MacroDroidRootBridge"
include(":app")
