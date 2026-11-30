pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Needed only for the PDFium bindings that Readium's PDF adapter depends on.
        maven("https://jitpack.io") {
            content { includeGroup("com.github.marain87") }
        }
    }
}
rootProject.name = "abs-reader"
include(":app")
