// Dépôt racine : ne déclare que les plugins, chaque module les applique.
// Depuis AGP 9, le support Kotlin est intégré : le plugin
// `org.jetbrains.kotlin.android` ne doit plus être appliqué aux modules Android.
plugins {
    id("com.android.application") version "9.0.1" apply false
    id("com.android.library") version "9.0.1" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.20" apply false
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}
