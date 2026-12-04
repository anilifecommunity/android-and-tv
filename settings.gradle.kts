pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://jitpack.io")
            content {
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
