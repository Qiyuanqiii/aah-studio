pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "AndroidAgentHarness"
include(":app")
include(":engine-lab", ":lab-compiler")
include(":kotlin-host")
include(":apk-pack")
include(":gradle-worker")
