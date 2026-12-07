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
    }
}

rootProject.name = "DKApp"

include(":app")
include(":core-audio")
include(":core-asr")
include(":core-mt")
include(":core-danish-nlp")
include(":core-data")
include(":core-dictionary")
include(":core-ui")
include(":feature-benchmark")
include(":feature-session")
include(":feature-review")
include(":feature-dictionary")
include(":feature-overlay")
include(":sherpa-onnx-aar")
include(":piper-phonemize-aar")

project(":sherpa-onnx-aar").projectDir = file("third_party/sherpa-onnx")
project(":piper-phonemize-aar").projectDir = file("third_party/piper-phonemize")
