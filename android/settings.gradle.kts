pluginManagement {
    repositories { google(); maven("https://maven-central.storage-download.googleapis.com/maven2/"); mavenCentral(); gradlePluginPortal() }
    resolutionStrategy {
        eachPlugin { if (requested.id.id == "org.jetbrains.kotlin.jvm") useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:2.0.21") }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); maven("https://maven-central.storage-download.googleapis.com/maven2/"); mavenCentral() }
}
rootProject.name = "pond-android"

// The verification engine and chain adapters live one level up, in this same repository.
val base = file(System.getenv("N2_BASE_DIR") ?: "..")
require(base.resolve("core/build.gradle.kts").isFile) { "REPOSITORY_ROOT_NOT_FOUND: $base" }
include(":core", ":testkit", ":app")
project(":core").projectDir = base.resolve("core")
project(":testkit").projectDir = base.resolve("testkit")
listOf("bitcoin-pow", "ethereum-sync-committee", "solana-alpenglow", "signed-log").forEach {
    include(":$it")
    project(":$it").projectDir = base.resolve("adapters/$it")
}
