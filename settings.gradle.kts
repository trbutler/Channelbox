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
        maven { url = uri("https://jitpack.io") } // libadb-android (CB-13 key injector)
        maven { url = uri("https://maven.mozilla.org/maven2") } // GeckoView (CB-18 inline player)
    }
}

rootProject.name = "Channelbox"
include(":app")
include(":inlineplayer")
