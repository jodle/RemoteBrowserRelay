pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google(); mavenCentral()
        // GeckoView (Mozilla's embeddable Firefox engine) is published only here.
        maven("https://maven.mozilla.org/maven2/") { content { includeGroup("org.mozilla.geckoview") } }
    }
}
rootProject.name = "NetworkRelay"
include(":app")
// Loads a bundled Chromium WebView APK for this app only (vendored; see third_party/webviewup/build.gradle).
include(":webviewup")
project(":webviewup").projectDir = file("third_party/webviewup")
