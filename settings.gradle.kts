pluginManagement {
    repositories {
        // Maven Central は Google のミラーを優先する (repo1.maven.org より安定しているため)。
        // ミラーに無いもの (公開直後など) は次の mavenCentral() から取る
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "GoogleMavenCentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "GoogleMavenCentralMirror" }
        mavenCentral()
    }
}

rootProject.name = "kompressor"
include(":zstd")
include(":zstd-okhttp")
include(":cli")
