plugins {
    kotlin("jvm")
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core"))
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
}

tasks.test { useJUnitPlatform() }

tasks.test {
    testLogging { events("started", "passed", "failed") }
    timeout.set(java.time.Duration.ofMinutes(4))
}
