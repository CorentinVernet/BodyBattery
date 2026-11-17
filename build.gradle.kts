// Root build file: declares plugins only, each module applies them.
// Since AGP 9, Kotlin support is built in: the `org.jetbrains.kotlin.android`
// plugin must no longer be applied to Android modules.
plugins {
    id("com.android.application") version "9.0.1" apply false
    id("com.android.library") version "9.0.1" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.20" apply false
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}