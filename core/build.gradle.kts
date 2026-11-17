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
    // Sur Android, org.json est fourni par le système ; cette dépendance sert
    // à compiler et tester le module seul, sans rien embarquer de lourd.
    implementation("org.json:json:20240303")

    // Algorithme et protocole n'en ont pas besoin, mais les apps qui consomment
    // ce module utilisent des coroutines : la déclarer ici évite un oubli.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")

    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "failed", "skipped") }
}
