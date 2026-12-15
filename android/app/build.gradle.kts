plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.publicphoneverifier.android"
    compileSdk = 35
    defaultConfig {
        applicationId = "org.publicphoneverifier.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 20
        versionName = "2.0"
        // Phones must have a hardware-backed key. Only the emulator test build (bench) turns this on.
        resValue("bool", "allow_software_key", "false")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // Same speed settings as the released app, signed with the test key; used only on the GitHub emulator.
    buildTypes.create("bench") { initWith(buildTypes.getByName("release")); resValue("bool", "allow_software_key", "true"); signingConfig = signingConfigs.getByName("debug"); matchingFallbacks += "release" }
    if (providers.gradleProperty("bench").isPresent) testBuildType = "bench"
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":bitcoin-pow"))
    implementation(project(":ethereum-sync-committee"))
    implementation(project(":solana-alpenglow"))
    implementation(project(":signed-log"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.85")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("org.bouncycastle:bcpkix-jdk18on:1.85")
}

kotlin { jvmToolchain(17) }

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty("attestation.testResources", file("src/test/resources").absolutePath)
    systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
    systemProperty("robolectric.dependency.repo.id", "google-mirror")
    systemProperty("pond.shots", layout.buildDirectory.dir("shots").get().asFile.absolutePath)
}
