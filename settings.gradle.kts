pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "lmstv"
include(":slimproto", ":cli")
// Android modules need the SDK: the TV app, the phone player and the code they share.
if (System.getenv("ANDROID_HOME") != null || file("local.properties").exists()) include(":shared", ":app", ":phone")
