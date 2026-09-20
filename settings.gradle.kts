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

rootProject.name = "PrivateRemoteControl"

include(":core-crypto")
include(":core-protocol")
include(":core-storage")
include(":core-network")
include(":app-controller")
include(":app-agent")
