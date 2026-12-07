pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com[.]android([.].*)?")
                includeGroupByRegex("androidx([.].*)?")
                includeGroupByRegex("com[.]google[.](android|testing)([.].*)?")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("com[.]android([.].*)?")
                includeGroupByRegex("androidx([.].*)?")
                includeGroupByRegex("com[.]google[.](android|testing)([.].*)?")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "tvLink"
include(":shared-protocol")
if (!providers.gradleProperty("protocolOnly").isPresent) {
    include(":phone", ":tv-receiver", ":test-source")
}
