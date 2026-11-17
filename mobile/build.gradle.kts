plugins {
    id("com.android.application")
}

android {
    namespace = "com.bodybattery"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bodybattery"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        jvmToolchain(21)
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
}

dependencies {
    implementation(project(":core"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // Material 3 : thèmes sombre/clair, cartes, boutons et typographie soignés
    implementation("com.google.android.material:material:1.12.0")

    // Data Layer : réception des mesures envoyées par la montre
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
}
