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
// 特权来源（architecture.md 2.4）：:priv 是约定和 helper 本体，每个来源一个模块，App 经 ServiceLoader 找到它们，
// 去掉一个来源模块照样能编、能跑
include(":priv", ":priv-root", ":priv-shizuku")
