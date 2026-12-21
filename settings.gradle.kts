pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Central rate limits hosted runners; its documented Google mirror serves the same coordinates.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        maven {
            url = uri("https://jitpack.io")
            content {
                includeModule("com.github.clquwu", "kotatsu-parsers-redo")
                includeGroup("com.github.Blatzar")
                includeGroup("com.github.teamnewpipe")
                includeModule("com.github.TeamNewPipe", "nanojson")
            }
        }
        maven {
            url = uri("https://maven.mozilla.org/maven2")
            content { includeGroupByRegex("org\\.mozilla.*") }
        }
    }
}

rootProject.name = "Anilife"
include(":app")
include(":benchmark")
include(":cloudstream-runtime")
include(":mihon-runtime")
