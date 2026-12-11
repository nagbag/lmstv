pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "lmstv"
include(":slimproto", ":cli")
if (System.getenv("ANDROID_HOME") != null || file("local.properties").exists()) include(":app")
