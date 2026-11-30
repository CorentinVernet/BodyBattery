import java.util.Properties

plugins {
    id("com.android.application")
}

/**
 * Google Drive backup is optional, and its configuration belongs to the owner's
 * Google Cloud project: the OAuth client id and secret are read from
 * `local.properties` (gitignored) and never committed.
 *
 *     drive.clientId=1234-abcdef.apps.googleusercontent.com
 *     drive.clientSecret=...
 *
 * The client is of type **Desktop app**: it is the one Google allows to return
 * the authorization code on a loopback address, which is what an installed app
 * can receive. A client of type *Android* refuses both the custom scheme and
 * loopback unless Google enables them on the client.
 *
 * The "secret" of a desktop client is documented by Google as
 * non-confidential: it is a public client, and PKCE protects the exchange. It
 * still stays out of the repository.
 *
 * With no value the feature is compiled in, but the screen says it is not
 * configured and nothing can be uploaded.
 */
val driveClientId: String = run {
    val props = Properties()
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { stream -> props.load(stream) }
    props.getProperty("drive.clientId", "").trim()
}

val driveClientSecret: String = run {
    val props = Properties()
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { stream -> props.load(stream) }
    props.getProperty("drive.clientSecret", "").trim()
}

android {
    namespace = "com.bodybattery"
    compileSdk = 36

    buildFeatures {
        // BuildConfig.DEBUG gates every log that can carry health values.
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.bodybattery"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        buildConfigField("String", "DRIVE_CLIENT_ID", "\"$driveClientId\"")
        buildConfigField("String", "DRIVE_CLIENT_SECRET", "\"$driveClientSecret\"")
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

    // Material 3: dark/light themes, cards, buttons and refined typography
    implementation("com.google.android.material:material:1.12.0")
}
