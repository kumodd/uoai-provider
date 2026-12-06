pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri(file("tts/local-maven")) }
    }
}
rootProject.name = "UniversalOfflineAI"
include(
    ":provider-app", ":core", ":inference", ":asr", ":tts", ":provider-api", ":client-management",
    ":plugins", ":android-integration", ":sdk",
)
if (file("sample-client").isDirectory) {
    include(":sample-client")
}
