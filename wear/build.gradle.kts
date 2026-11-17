plugins {
    id("com.android.application")
}

android {
    namespace = "com.bodybattery.wear"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bodybattery.wear"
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

    // Watch sensors (heart rate, steps)
    implementation("androidx.health:health-services-client:1.1.0")
    // Health Services returns ListenableFuture (Guava): without this
    // dependency even the method signatures are inaccessible.
    implementation("com.google.guava:guava:32.0.1-android")

    // Data Layer: sending readings to the phone
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
}
