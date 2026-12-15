pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "ScrcpyPluginRuntime"

include(":core")
project(":core").projectDir = file("../scrcpy_plugin/core")

include(":agent-bootstrap")
project(":agent-bootstrap").projectDir = file("agent-bootstrap")
