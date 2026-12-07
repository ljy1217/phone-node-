plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }
dependencies {
    testImplementation(project(":core")); testImplementation(project(":adapters:solana-compatible"))
    testImplementation(kotlin("test")); testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
}
tasks.test { useJUnitPlatform(); testLogging { events("passed", "failed", "skipped"); showStandardStreams = true } }
