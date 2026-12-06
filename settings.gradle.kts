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
        // Termux 的 terminal-emulator / terminal-view 通过 JitPack 发布
        maven("https://jitpack.io")
    }
}
rootProject.name = "antty"
include(":app")
