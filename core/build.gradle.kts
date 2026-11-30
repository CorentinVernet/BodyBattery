plugins {
    id("org.jetbrains.kotlin.jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(21)
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    // On Android, org.json is provided by the platform; this dependency only
    // lets the module compile and be tested on its own, with no heavy payload.
    implementation("org.json:json:20240303")

    // The algorithm and protocol do not need it, but the apps consuming this
    // module use coroutines: declaring it here prevents a missing dependency.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "failed", "skipped") }
}
