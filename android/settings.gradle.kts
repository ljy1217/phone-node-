pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
    resolutionStrategy {
        eachPlugin { if (requested.id.id == "org.jetbrains.kotlin.jvm") useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:2.0.21") }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "N2-2-Android"

// N2-1 remains an external, unchanged baseline. CI/local integration sets N2_BASE_DIR
// to the root containing core/. The Bitcoin adapter is optional until worker 2 merges it.
val candidates = listOfNotNull(
    System.getenv("N2_BASE_DIR")?.let { file(it) },
    file("../.."), file("../../N2-1"), file("../../N2-1-2"), file("../../N2-1-원본")
).distinct()
val base = candidates.firstOrNull { it.resolve("core/build.gradle.kts").isFile }
    ?: error("N2_BASE_NOT_FOUND: set N2_BASE_DIR to the unchanged N2-1 baseline root (core/ required)")
include(":core", ":app")
project(":core").projectDir = base.resolve("core")
val bitcoinAdapterDir = base.resolve("adapters/bitcoin-pow")
if (bitcoinAdapterDir.resolve("build.gradle.kts").isFile) {
    include(":bitcoin-pow")
    project(":bitcoin-pow").projectDir = bitcoinAdapterDir
}
include(":solana-compatible")
project(":solana-compatible").projectDir = base.resolve("adapters/solana-compatible")
project(":app").projectDir = file("app")
