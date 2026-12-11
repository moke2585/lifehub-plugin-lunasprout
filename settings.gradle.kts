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
        // 本机联调：先解析宿主 `publishToMavenLocal` 发布的 SDK 构件，再走远程仓库。
        mavenLocal()
        maven {
            name = "LifeHubSdk"
            url = uri(providers.gradleProperty("lifehubSdkRepoUrl").get())
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "lifehub-plugin-lunasprout"

// 根项目即插件共享库；apk 模块沿用宿主时代的路径名，保持产物文件名（lunasprout-apk-*.apk）
// 与构建任务名（:plugins:lunasprout-apk:*）不变。本仓库自 ADR-0016 起独立构建。
include(":plugins:lunasprout-apk")
project(":plugins:lunasprout-apk").projectDir = file("apk")
