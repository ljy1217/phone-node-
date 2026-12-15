pluginManagement {
    repositories { maven("https://maven-central.storage-download.googleapis.com/maven2/"); mavenCentral(); gradlePluginPortal() }
    resolutionStrategy { eachPlugin { if (requested.id.id == "org.jetbrains.kotlin.jvm") useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}") } }
}
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { maven("https://maven-central.storage-download.googleapis.com/maven2/"); mavenCentral() } }
rootProject.name = "N2-1-2"
include("core", "adapters:solana-compatible", "adapters:bitcoin-pow", "adapters:ethereum-sync-committee", "test")
include("adapters:solana-alpenglow")
include("adapters:signed-log", "testkit")
